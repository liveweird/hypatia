package ch.nokillswit

import ch.nokillswit.catalog.KeyKind
import ch.nokillswit.catalog.TableType
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.CertificateRefusal
import ch.nokillswit.connectors.CertificateRefused
import ch.nokillswit.connectors.ClickHouseConnector
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.ConnectionTarget
import ch.nokillswit.connectors.ConnectorException
import ch.nokillswit.connectors.SchemaLimits
import ch.nokillswit.connectors.connectionProblem
import ch.nokillswit.connectors.TableName
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.ServerSocket
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [ClickHouseConnector] against a stub of ClickHouse's HTTP interface: what it asks, what it makes of the answers, how it fails. */
class ClickHouseConnectorTest {
    private val connector = ClickHouseConnector()
    private val stubs = mutableListOf<ClickHouseStub>()

    @AfterTest
    fun stopStubs() = stubs.forEach { it.close() }

    private fun stub(secure: Boolean = false) = ClickHouseStub(secure = secure).also { stubs += it }

    private fun ClickHouseStub.target(
        password: String = "ch-secret",
        tls: TlsMode = TlsMode.DISABLED,
        schemas: List<String> = emptyList(),
        host: String = "127.0.0.1",
        port: Int = this.port,
        // Most of these tests are about something else and speak plain HTTP to a stub, which only an administrator's word allows.
        permitted: Boolean = true,
    ) = ConnectionTarget(host, port, "shop", "reader", password, tls, schemas, permitted)

    private fun problemOf(block: () -> Unit): ConnectionProblem = assertFailsWith<ConnectorException> { block() }.problem

    @Test
    fun `a connection test returns the version and the databases that are not the engine's own`() {
        val stub = stub()

        val facts = connector.test(stub.target())

        assertEquals("24.8.4.13", facts.version)
        assertEquals(listOf("logs", "shop"), facts.schemas)
        assertEquals(listOf("logs", "shop"), connector.test(stub.target()).schemas)
        assertEquals(listOf("shop"), connector.test(stub.target(schemas = listOf("shop", "nope"))).schemas)
    }

    @Test
    fun `databases become schemas, system ones left out, and the schemas filter narrows them`() {
        val stub = stub()

        val all = connector.read(stub.target())
        val narrowed = connector.read(stub.target(schemas = listOf("logs")))

        assertEquals(listOf("logs", "shop"), all.map { it.name })
        assertEquals("The shop", all.last().comment)
        assertNull(all.first().comment)
        assertEquals(listOf(null, ClickHouseStub.SHOP_UUID), all.map { it.externalId }, "the engine's id, where the database has one")
        assertEquals(listOf("logs"), narrowed.map { it.name })
        assertEquals(listOf("access"), narrowed.single().tables.map { it.name })
    }

    @Test
    fun `table engines become table types, hidden storage is skipped and comments and row counts come along`() {
        val shop = connector.read(stub().target()).single { it.name == "shop" }

        val tables = shop.tables.associateBy { it.name }

        assertEquals(setOf("dict", "events", "events_daily", "mem", "remote", "v_users"), tables.keys)
        assertEquals(TableType.TABLE, tables.getValue("events").type)
        assertEquals(TableType.TABLE, tables.getValue("mem").type)
        assertEquals(TableType.MATERIALIZED_VIEW, tables.getValue("events_daily").type)
        assertEquals(TableType.VIEW, tables.getValue("v_users").type)
        assertEquals(TableType.DICTIONARY, tables.getValue("dict").type)
        assertEquals(TableType.FOREIGN_TABLE, tables.getValue("remote").type, "an engine for another system")
        assertEquals("What happened", tables.getValue("events").comment)
        assertNull(tables.getValue("mem").comment)
        assertEquals(1_200L, tables.getValue("events").rowEstimate)
        assertNull(tables.getValue("v_users").rowEstimate)
        assertEquals(ClickHouseStub.EVENTS_UUID, tables.getValue("events").externalId)
        assertNull(tables.getValue("v_users").externalId, "no uuid is no identity")
    }

    @Test
    fun `columns carry their types, defaults, computed kinds and the facts of the type`() {
        val events = connector.read(stub().target()).single { it.name == "shop" }.tables.single { it.name == "events" }

        val columns = events.columns.associateBy { it.name }

        assertEquals(listOf("id", "day", "payload", "tags", "price", "tag", "ts", "state", "doubled"), events.columns.map { it.name })
        assertEquals("Row id", columns.getValue("id").comment)
        assertFalse(columns.getValue("id").nullable)
        assertTrue(columns.getValue("payload").nullable)
        assertEquals(8L, columns.getValue("id").facts?.byteLength)
        assertEquals("Array", columns.getValue("tags").facts?.typeName)
        assertEquals(18, columns.getValue("price").facts?.precision)
        assertEquals(4, columns.getValue("price").facts?.scale)
        assertEquals(8L, columns.getValue("price").facts?.byteLength)
        assertEquals("0", columns.getValue("price").defaultExpression)
        assertFalse(columns.getValue("price").generated, "a default is not a computed column")
        assertEquals(16L, columns.getValue("tag").facts?.byteLength)
        assertTrue(columns.getValue("ts").generated)
        assertEquals("now64(3)", columns.getValue("ts").defaultExpression)
        assertEquals("""["new","paid"]""", columns.getValue("state").facts?.allowedValues)
        assertNull(columns.getValue("tags").facts?.allowedValues)
        assertTrue(columns.getValue("doubled").generated)
        assertNull(columns.getValue("id").defaultExpression)
    }

    @Test
    fun `the primary, sorting and partition keys and the views a table feeds are read`() {
        val shop = connector.read(stub().target()).single { it.name == "shop" }.tables.associateBy { it.name }

        val keys = shop.getValue("events").keys
        assertEquals(listOf(KeyKind.PRIMARY_KEY, KeyKind.SORTING_KEY, KeyKind.PARTITION_KEY), keys.map { it.kind })
        assertEquals(listOf("id"), keys[0].columns)
        assertEquals(listOf("id", "day"), keys[1].columns)
        assertEquals("id, day", keys[1].definition)
        assertEquals(listOf("day"), keys[2].columns)
        assertEquals("toYYYYMM(day)", keys[2].definition)
        assertEquals(emptyList(), shop.getValue("mem").keys)
        assertEquals(listOf(TableName("shop", "events")), shop.getValue("events_daily").derivedFrom, "a view lists what feeds it")
        assertEquals(emptyList(), shop.getValue("events").derivedFrom)
        assertEquals(emptyList(), shop.getValue("events").references)
    }

    @Test
    fun `it signs in with the account it was given and asks only for the system tables`() {
        val stub = stub()

        connector.read(stub.target())

        assertEquals(3, stub.queries.size)
        assertTrue(stub.queries.all { it.startsWith("SELECT") })
        assertTrue(stub.queries.all { Regex("""FROM system\.(databases|tables|columns)""").containsMatchIn(it) })
        assertTrue(stub.queries.none { "shop." in it || "FROM shop" in it })
        assertEquals(setOf("shop"), stub.databasesSeen.toSet())
        assertEquals(setOf("identity"), stub.encodingsAsked.toSet(), "a compressed answer could unpack into one that fills the memory")
    }

    @Test
    fun `a wrong password, a refusal and the server's own codes become the problems they mean`() {
        val stub = stub()
        assertEquals(ConnectionProblem.AUTHENTICATION_FAILED, problemOf { connector.test(stub.target(password = "wrong")) })

        for ((fault, expected) in listOf(
            StubFault.Fails(403, 516) to ConnectionProblem.AUTHENTICATION_FAILED,
            StubFault.Fails(403, 192) to ConnectionProblem.AUTHENTICATION_FAILED,
            StubFault.Fails(403, 193) to ConnectionProblem.AUTHENTICATION_FAILED,
            StubFault.Fails(403, 194) to ConnectionProblem.AUTHENTICATION_FAILED,
            StubFault.Fails(404, 81) to ConnectionProblem.DATABASE_NOT_FOUND,
            StubFault.Fails(500, 497) to ConnectionProblem.PERMISSION_DENIED,
            StubFault.Fails(500, 159) to ConnectionProblem.TIMED_OUT,
            StubFault.Fails(500, 209) to ConnectionProblem.TIMED_OUT,
            StubFault.Fails(401, null) to ConnectionProblem.AUTHENTICATION_FAILED,
            StubFault.Fails(403, null) to ConnectionProblem.AUTHENTICATION_FAILED,
            StubFault.Fails(500, 62) to ConnectionProblem.FAILED,
            StubFault.Fails(502, null) to ConnectionProblem.FAILED,
            StubFault.Fails(404, null) to ConnectionProblem.FAILED,
        )) {
            stub.fault = fault
            val failure = assertFailsWith<ConnectorException> { connector.read(stub.target()) }
            assertEquals(expected, failure.problem, "status ${(fault as StubFault.Fails).status} code ${fault.exceptionCode}")
            assertNull(failure.detail)
            assertFalse("ch-secret" in failure.message.orEmpty(), "what the server said about the password is not passed on")
        }
    }

    @Test
    fun `an answer that is not rows is a failure that blames the server, and too large an answer is refused`() {
        val stub = stub()

        stub.fault = StubFault.Garbage("this is not json\n")
        val garbage = assertFailsWith<ConnectorException> { connector.read(stub.target()) }
        assertEquals(ConnectionProblem.FAILED, garbage.problem)
        assertEquals("The server did not answer like ClickHouse", garbage.detail)

        for (answer in listOf("{\"not\":\"a row\"}\n", "[]\n", "[[\"a list\"]]\n", "\n")) {
            stub.fault = StubFault.Garbage(answer)
            assertEquals(ConnectionProblem.FAILED, problemOf { connector.test(stub.target()) }, answer)
        }

        stub.fault = StubFault.Huge(lines = 70, lineLength = 1_000_000)
        val large = assertFailsWith<ConnectorException> { connector.read(stub.target()) }
        assertEquals(ConnectionProblem.TOO_LARGE, large.problem)
        assertEquals("The answer is too large", large.detail)
    }

    @Test
    fun `one row may not be endless either, and an answer may end without a line break`() {
        val stub = stub()

        for (ended in listOf(true, false)) {
            stub.fault = StubFault.OneRow(2 * 1024 * 1024, ended)
            assertEquals(ConnectionProblem.TOO_LARGE, problemOf { connector.test(stub.target()) })
        }

        stub.fault = StubFault.Garbage("[\"24.8\",null,null]")
        assertEquals("24.8", connector.test(stub.target()).version)
    }

    @Test
    fun `a row is refused by the values in it before they are in memory, and by how deep it goes`() {
        val stub = stub()

        stub.fault = StubFault.Garbage("[${"0,".repeat(20_000)}0]\n")
        assertEquals(ConnectionProblem.TOO_LARGE, problemOf { connector.test(stub.target()) })

        stub.fault = StubFault.Garbage("[".repeat(100_000) + "\n")
        assertEquals(ConnectionProblem.FAILED, problemOf { connector.test(stub.target()) })
    }

    @Test
    fun `a connection test counts schemas like an import does, and only those that were asked for`() {
        val stub = stub()
        stub.fault = StubFault.Garbage((0..SchemaLimits.MAX_SCHEMAS).joinToString("\n") { "[\"d$it\",\"\",null]" })

        assertEquals(ConnectionProblem.TOO_LARGE, problemOf { connector.test(stub.target()) })
        assertEquals(listOf("d7"), connector.test(stub.target(schemas = listOf("d7"))).schemas)
    }

    @Test
    fun `a name no database has is refused, not kept`() {
        val stub = stub()
        stub.fault = StubFault.Garbage("[\"${"n".repeat(SchemaLimits.MAX_NAME + 1)}\",\"\",null]\n")

        val refused = assertFailsWith<ConnectorException> { connector.test(stub.target()) }

        assertEquals(ConnectionProblem.TOO_LARGE, refused.problem)
        assertEquals("A name of more than 500 characters", refused.detail)
    }

    @Test
    fun `a closed port, an unresolvable name and a forbidden address are unreachable`() {
        val closed = ServerSocket(0).use { it.localPort }
        val stub = stub()

        assertEquals(ConnectionProblem.UNREACHABLE, problemOf { connector.test(stub.target(port = closed)) })
        assertEquals(ConnectionProblem.UNREACHABLE, problemOf { connector.read(stub.target(host = "no-such-host.invalid")) })
        assertEquals(ConnectionProblem.UNREACHABLE, problemOf { connector.read(stub.target(host = "169.254.169.254")) })
    }

    @Test
    fun `encryption is asked for over https, without checking the certificate unless verification is wanted`() {
        val secure = stub(secure = true)

        assertEquals("24.8.4.13", connector.test(secure.target(tls = TlsMode.REQUIRED)).version)
        assertEquals(listOf("logs", "shop"), connector.read(secure.target(tls = TlsMode.REQUIRED)).map { it.name })
        assertEquals(ConnectionProblem.CERTIFICATE_NOT_TRUSTED, problemOf { connector.test(secure.target(tls = TlsMode.VERIFIED)) })

        val plain = stub()
        val problem = problemOf { connector.test(plain.target(tls = TlsMode.REQUIRED)) }
        assertTrue(problem in setOf(ConnectionProblem.TLS_FAILED, ConnectionProblem.UNREACHABLE))
        assertTrue(plain.queries.isEmpty() || plain.queries.all { it.startsWith("SELECT") })
    }

    /** A server reached by a name its certificate does not carry, which has two addresses that OkHttp tries one after the other. */
    @Test
    fun `a certificate for another name is another host, also where the host has more addresses than one`() {
        val secure = stub(secure = true)
        withJvmTrust(secure.certificate.certificate) {
            // The control: by the address the certificate carries, it is taken.
            assertEquals("24.8.4.13", connector.test(secure.target(tls = TlsMode.VERIFIED, permitted = false)).version)
            val asked = secure.queries.size
            // `localhost` is 127.0.0.1 and, where the machine has it, ::1 too, where nothing listens: the last failure is a refused
            // connection, and the refusal of the certificate is among the suppressed ones.
            val byName = secure.target(tls = TlsMode.VERIFIED, host = "localhost")
            assertEquals(ConnectionProblem.CERTIFICATE_OTHER_HOST, problemOf { connector.test(byName) })
            assertEquals(asked, secure.queries.size, "a request went to a server whose certificate is for another name")
        }
    }

    /** A name the JDK calls illegal, which the host syntax allows and worked before: the path is proven, and then the name is read. */
    @Test
    fun `a host with an underscore is gone on to when the certificate carries it, and not when it does not`() {
        val root = TestCertificates.authority()
        withJvmTrust(root.certificate) {
            for ((host, name) in listOf(
                TestNameResolver.UNDERSCORE to "my_db",
                TestNameResolver.UNDERSCORE_DOMAIN to "my_db.internal",
                TestNameResolver.UNDERSCORE_SUB to "*.db.internal",
            )) {
                val right = ClickHouseStub(secure = true, certificate = TestCertificates.server(name, issuer = root)).also { stubs += it }
                val target = right.target(tls = TlsMode.VERIFIED, host = host, permitted = false)
                assertEquals("24.8.4.13", connector.test(target).version, host)
            }
            val refused = mapOf(
                "another name" to TestCertificates.server("other_db", issuer = root),
                "only a common name" to TestCertificates.server(issuer = root, subject = "my_db"),
                "a wildcard of one label" to TestCertificates.server("*.internal", issuer = root),
            )
            for ((way, certificate) in refused) {
                val wrong = ClickHouseStub(secure = true, certificate = certificate).also { stubs += it }
                val target = wrong.target(tls = TlsMode.VERIFIED, host = TestNameResolver.UNDERSCORE_DOMAIN, permitted = false)
                assertEquals(ConnectionProblem.CERTIFICATE_OTHER_HOST, problemOf { connector.test(target) }, way)
                assertEquals(emptyList(), wrong.queries.toList(), "a request went to a server whose certificate is for another name: $way")
            }
        }
    }

    /**
     * OkHttp checks the name once more after the handshake, with its own rules: where only a common name carries it, the JDK takes it
     * and OkHttp does not. That the check is still on is what keeps a certificate without alternative names out.
     */
    @Test
    fun `a certificate that has the name only as its common name is another host, which only OkHttp's own check says`() {
        val root = TestCertificates.authority()
        val onlyCommonName = TestCertificates.server(issuer = root, subject = TestNameResolver.PLAIN)
        val stub = ClickHouseStub(secure = true, certificate = onlyCommonName).also { stubs += it }
        withJvmTrust(root.certificate) {
            val target = stub.target(tls = TlsMode.VERIFIED, host = TestNameResolver.PLAIN, permitted = false)
            assertEquals(ConnectionProblem.CERTIFICATE_OTHER_HOST, problemOf { connector.test(target) })
            assertEquals(emptyList(), stub.queries.toList(), "a request went to a server that the name check of OkHttp refused")
        }
    }

    @Test
    fun `a failure of TLS that is among the suppressed ones of a refused connection is still a failure of TLS`() {
        val refusal = SSLHandshakeException("the certificate")
        val refused = ConnectException("refused").apply { addSuppressed(refusal) }
        assertEquals(ConnectionProblem.TLS_FAILED, refused.connectionProblem())
        // What ServerTrust said, and OkHttp's own check of the name, are told apart.
        for ((refusing, problem) in mapOf(
            CertificateRefusal.EXPIRED to ConnectionProblem.CERTIFICATE_EXPIRED,
            CertificateRefusal.OTHER_HOST to ConnectionProblem.CERTIFICATE_OTHER_HOST,
            CertificateRefusal.NOT_TRUSTED to ConnectionProblem.CERTIFICATE_NOT_TRUSTED,
            CertificateRefusal.NAME_NOT_ASKED to ConnectionProblem.TLS_FAILED,
            CertificateRefusal.OTHER to ConnectionProblem.TLS_FAILED,
        )) {
            val inCauses = SSLHandshakeException("x").apply { initCause(CertificateRefused(refusing)) }
            assertEquals(problem, inCauses.connectionProblem(), "$refusing")
            assertEquals(problem, ConnectException("refused").apply { addSuppressed(inCauses) }.connectionProblem(), "$refusing")
        }
        val theirs = ConnectException("refused").apply { addSuppressed(SSLPeerUnverifiedException("Hostname not verified")) }
        assertEquals(ConnectionProblem.CERTIFICATE_OTHER_HOST, theirs.connectionProblem())
        assertEquals(ConnectionProblem.UNREACHABLE, ConnectException("refused").connectionProblem())
        assertEquals(ConnectionProblem.TIMED_OUT, InterruptedIOException("timeout").connectionProblem())
        assertEquals(ConnectionProblem.TLS_FAILED, IOException("wrapped", SSLHandshakeException("the certificate")).connectionProblem())
    }

    @Test
    fun `an expired certificate and one nobody vouches for are told apart, and nothing is asked`() {
        val root = TestCertificates.authority()
        val lapsed = TestCertificates.server("127.0.0.1", issuer = root, dates = TestCertificates.expired())
        val expired = ClickHouseStub(secure = true, certificate = lapsed).also { stubs += it }
        val unknown = TestCertificates.server("127.0.0.1", issuer = TestCertificates.authority("stranger"))
        val stranger = ClickHouseStub(secure = true, certificate = unknown).also { stubs += it }
        withJvmTrust(root.certificate) {
            for ((stub, problem) in listOf(
                expired to ConnectionProblem.CERTIFICATE_EXPIRED,
                stranger to ConnectionProblem.CERTIFICATE_NOT_TRUSTED,
            )) {
                val target = stub.target(tls = TlsMode.VERIFIED, permitted = false)
                assertEquals(problem, problemOf { connector.test(target) })
                assertEquals(emptyList(), stub.queries.toList(), "a request went to a server whose certificate was refused")
            }
        }
    }

    @Test
    fun `a server whose certificate was not checked is asked nothing, because every request carries the password`() {
        val plain = stub()
        val secure = stub(secure = true)
        val withoutPermission = listOf(
            "plain HTTP" to plain.target(tls = TlsMode.DISABLED, permitted = false),
            "an unchecked certificate over plain HTTP" to plain.target(tls = TlsMode.REQUIRED, permitted = false),
            "an unchecked certificate" to secure.target(tls = TlsMode.REQUIRED, permitted = false),
        )
        for ((way, target) in withoutPermission) {
            assertEquals(ConnectionProblem.PASSWORD_WITHHELD, problemOf { connector.test(target) }, way)
            assertEquals(ConnectionProblem.PASSWORD_WITHHELD, problemOf { connector.read(target) }, way)
        }
        // A checked certificate needs no word, and this one is refused before a single request leaves.
        val verified = secure.target(tls = TlsMode.VERIFIED, permitted = false)
        assertEquals(ConnectionProblem.CERTIFICATE_NOT_TRUSTED, problemOf { connector.test(verified) })
        val sent = plain.queries.toList() + secure.queries.toList()
        assertEquals(emptyList(), sent, "something was sent to a server that may not have the password")
    }

    /** The canary: with the administrator's word the same servers are asked, so that the test above can see a request leave. */
    @Test
    fun `the same servers are asked when an administrator allowed it`() {
        val plain = stub()
        val secure = stub(secure = true)

        assertEquals("24.8.4.13", connector.test(plain.target(tls = TlsMode.DISABLED, permitted = true)).version)
        assertEquals("24.8.4.13", connector.test(secure.target(tls = TlsMode.REQUIRED, permitted = true)).version)
        assertTrue(plain.queries.isNotEmpty() && secure.queries.isNotEmpty())
    }

    @Test
    fun `a redirect is not followed, so the password goes to no other server`() {
        val elsewhere = stub()
        val plain = stub().apply { fault = StubFault.Redirects("http://127.0.0.1:${elsewhere.port}/") }
        val secure = stub(secure = true).apply { fault = StubFault.Redirects("http://127.0.0.1:${elsewhere.port}/") }

        assertEquals(ConnectionProblem.FAILED, problemOf { connector.test(plain.target(tls = TlsMode.DISABLED)) })
        assertEquals(ConnectionProblem.FAILED, problemOf { connector.test(secure.target(tls = TlsMode.REQUIRED)) })
        assertEquals(1, plain.queries.size)
        assertEquals(1, secure.queries.size)
        assertEquals(emptyList(), elsewhere.queries.toList(), "somebody came")
    }

    /** OkHttp would send a `GET` again by itself after either of these; `Retry-After: 0` is what invites it after a `503`. */
    @Test
    fun `a statement is sent once, also when the answer invites another try`() {
        for (status in listOf(503, 408)) {
            val busy = stub().apply { fault = StubFault.Fails(status, retryAfter = "0") }
            assertEquals(ConnectionProblem.FAILED, problemOf { connector.read(busy.target()) }, "$status")
            assertEquals(1, busy.queries.size, "statements sent to a server that answers $status")
        }
    }

    /** Behind a load balancer another connection could lead to another replica, which may know other tables. */
    @Test
    fun `the statements of an import come on one connection`() {
        val plain = stub()
        connector.read(plain.target())
        assertEquals(3, plain.clientPorts.size)
        assertEquals(1, plain.clientPorts.toSet().size, "connections of one import")
    }

    /** The second statement of an import: on a connection that has been used, OkHttp takes a lost answer for a stale connection. */
    @Test
    fun `a statement whose connection is lost is not sent again`() {
        val dropping = stub().apply { fault = StubFault.Drops("FROM system.tables") }
        assertEquals(ConnectionProblem.UNREACHABLE, problemOf { connector.read(dropping.target()) })
        assertEquals(1, dropping.queries.count { "FROM system.tables" in it })
        assertEquals(2, dropping.queries.size)
    }

    /** Going on to the next address of a host is no second sending: nothing was sent to the first. */
    @Test
    fun `a host whose first address does not answer is reached by the next one`() {
        val plain = stub()
        assertEquals("24.8.4.13", connector.test(plain.target(host = TestNameResolver.FIRST_ADDRESS_CLOSED)).version)
        assertEquals(2, plain.queries.size)
    }
}
