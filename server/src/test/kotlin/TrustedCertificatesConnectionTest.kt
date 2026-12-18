package ch.nokillswit

import ch.nokillswit.catalog.DatabaseConnectionRequest
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.DatabaseRequest
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.ConnectionTarget
import ch.nokillswit.connectors.PostgresConnector
import ch.nokillswit.connectors.sha256
import ch.nokillswit.sync.SyncStatus
import io.ktor.client.HttpClient
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import okhttp3.tls.HeldCertificate
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.Transferable
import org.testcontainers.utility.DockerImageName

/**
 * The certificates stored with a connection, from the form to the handshake: through the whole application, against a server of each
 * engine. Only what was given vouches (the JVM's own trust does not count beside it), the name is still checked, and a server that was
 * refused gets nothing of the account.
 */
class TrustedCertificatesConnectionTest {
    private val sources = listOf(DatabaseEngine.MYSQL to MySqlSource.MYSQL, DatabaseEngine.MARIADB to MySqlSource.MARIADB)

    private fun mySql(source: MySqlSource, user: String, pem: String?, host: String? = null): DatabaseConnectionRequest {
        val target = source.target(user)
        return connectionTo(host ?: target.host, target.port, "sales", user, MySqlSource.READER_PASSWORD, TlsMode.VERIFIED)
            .copy(trustedCertificates = pem)
    }

    private fun postgres(port: Int, pem: String?) =
        connectionTo("127.0.0.1", port, "x", "reader", "pg-secret", TlsMode.VERIFIED).copy(trustedCertificates = pem)

    private suspend fun ApplicationTestBuilder.admin(): HttpClient {
        usePostgresTestcontainer()
        return catalogAdmin()
    }

    /** Another self-signed certificate for the same address, under a subject of its own: the one that is not the server's. */
    private fun stranger() = TestCertificates.server("127.0.0.1", subject = "stranger")

    private val aboutCertificates = setOf(
        ConnectionProblem.CERTIFICATE_NOT_TRUSTED,
        ConnectionProblem.CERTIFICATE_OTHER_HOST,
        ConnectionProblem.CERTIFICATE_EXPIRED,
    )

    // MySQL and MariaDB: the containers have a certificate of an authority that no JVM knows, for `localhost`.

    @Test
    fun `only what was given vouches, so a server the JVM itself trusts is refused when another certificate is given`() = testApplication {
        val admin = admin()
        for ((engine, source) in sources) {
            source.shop()
            val reader = source.createReader()
            val stranger = TestCertificates.authority("stranger")
            source.trusting().use {
                // The control: nothing given, so the JVM's trust decides, and it holds the authority of the server.
                val byDefault = admin.addDatabase(engine = engine, connection = mySql(source, reader, null))
                assertTrue(admin.connectionTest(byDefault.id).ok, "$engine: the JVM trusts this server")

                val other = admin.addDatabase(engine = engine, connection = mySql(source, reader, stranger.certificatePem()))
                val refused = admin.connectionTest(other.id)
                assertFalse(refused.ok)
                assertEquals(ConnectionProblem.CERTIFICATE_NOT_TRUSTED, refused.problem, "$engine: only what was given vouches")
            }
        }
    }

    @Test
    fun `the authority of the server given, or the server's own certificate, is enough, and the name is still checked`() = testApplication {
        val admin = admin()
        for ((engine, source) in sources) {
            source.shop()
            val reader = source.createReader()
            for ((what, pem) in mapOf("its authority" to source.authorityPem, "its own certificate" to source.certificatePem)) {
                val db = admin.addDatabase(engine = engine, connection = mySql(source, reader, pem))
                val result = admin.connectionTest(db.id)
                assertTrue(result.ok, "$engine, $what: ${result.problem}")
                assertTrue(result.schemas.isNotEmpty())
            }
            val elsewhere = admin.addDatabase(engine = engine, connection = mySql(source, reader, source.authorityPem, host = "127.0.0.1"))
            assertEquals(ConnectionProblem.CERTIFICATE_OTHER_HOST, admin.connectionTest(elsewhere.id).problem, "$engine: the name")
        }
    }

    @Test
    fun `a MySQL whose authority was given is imported`() = testApplication {
        val admin = admin()
        val source = MySqlSource.MYSQL.shop()
        val db = admin.addDatabase(
            engine = DatabaseEngine.MYSQL,
            connection = mySql(source, source.createReader("SELECT, SHOW VIEW"), source.authorityPem),
        )
        val run = admin.importOverConnection(db.id)
        assertEquals(SyncStatus.SUCCEEDED, run.run.status)
        assertEquals(2, run.run.summary.added.schemas)
    }

    // ClickHouse: HTTPS to a stub with a certificate of its own.

    @Test
    fun `ClickHouse over HTTPS is let in by the certificate given, and by nothing else`() = testApplication {
        val admin = admin()
        ClickHouseStub(secure = true).use { stub ->
            fun connection(pem: String?) =
                connectionTo("127.0.0.1", stub.port, "shop", "reader", "ch-secret", TlsMode.VERIFIED).copy(trustedCertificates = pem)
            val stranger = stranger()
            val given = admin.addDatabase(engine = DatabaseEngine.CLICKHOUSE, connection = connection(stub.certificate.certificatePem()))
            assertTrue(admin.connectionTest(given.id).ok, "the certificate that was given")
            assertEquals(SyncStatus.SUCCEEDED, admin.importOverConnection(given.id).run.status)

            jvmTrusting(stub.certificate.certificate).use {
                val trustedByJvm = admin.addDatabase(engine = DatabaseEngine.CLICKHOUSE, connection = connection(null))
                assertTrue(admin.connectionTest(trustedByJvm.id).ok, "the control: the JVM trusts it")
                val before = stub.queries.size
                val other = admin.addDatabase(engine = DatabaseEngine.CLICKHOUSE, connection = connection(stranger.certificatePem()))
                assertEquals(ConnectionProblem.CERTIFICATE_NOT_TRUSTED, admin.connectionTest(other.id).problem)
                assertEquals(before, stub.queries.size, "a request went to a server that nobody given vouches for")
            }
        }
    }

    // PostgreSQL: a server that speaks its way into TLS and shows a certificate, and records what arrives.

    private fun FakeTlsServer.assertGoneOnFrom() = next().let {
        assertTrue(it.handshaken)
        assertTrue("reader" in it.insideTls.decodeToString(), "the client did not go on to name itself")
    }

    private fun FakeTlsServer.assertNothingCame() = next().let {
        assertEquals(8, it.beforeTls.size, "what the driver sent before TLS: its request for it")
        assertEquals(0, it.insideTls.size, "something came inside TLS to a server that was refused")
    }

    @Test
    fun `PostgreSQL is gone on with when the certificate given vouches for it, and the JVM's trust is not asked`() = testApplication {
        val admin = admin()
        val own = TestCertificates.server("127.0.0.1")
        FakeTlsServer(TestCertificates.serving(own), speaksPostgres = true).use { server ->
            val db = admin.addDatabase(connection = postgres(server.port, own.certificatePem()))
            assertFalse(admin.connectionTest(db.id).problem in aboutCertificates)
            server.assertGoneOnFrom()

            // The control for what follows: the JVM trusts this server, and nothing is sent to it all the same.
            jvmTrusting(own.certificate).use {
                val other = admin.addDatabase(connection = postgres(server.port, stranger().certificatePem()))
                assertEquals(ConnectionProblem.CERTIFICATE_NOT_TRUSTED, admin.connectionTest(other.id).problem)
                server.assertNothingCame()
                val none = admin.addDatabase(connection = postgres(server.port, null))
                assertFalse(admin.connectionTest(none.id).problem in aboutCertificates, "the JVM's trust decides without any given")
                server.assertGoneOnFrom()
            }
            assertEquals(0, server.unseen())
        }
    }

    @Test
    fun `a certificate given that is for another name, or has run out, vouches for nobody and nothing is sent`() = testApplication {
        val admin = admin()
        val elsewhere = TestCertificates.server("other.internal")
        val expired = TestCertificates.server("127.0.0.1", dates = TestCertificates.expired())
        val cases: Map<HeldCertificate, ConnectionProblem> = mapOf(
            elsewhere to ConnectionProblem.CERTIFICATE_OTHER_HOST,
            expired to ConnectionProblem.CERTIFICATE_EXPIRED,
        )
        for ((shown, problem) in cases) {
            FakeTlsServer(TestCertificates.serving(shown), speaksPostgres = true).use { server ->
                // An expired certificate may be stored, and says that it has run out.
                val db = admin.addDatabase(connection = postgres(server.port, shown.certificatePem()))
                assertEquals(problem, admin.connectionTest(db.id).problem)
                server.assertNothingCame()
            }
        }
    }

    @Test
    fun `the same server is refused once the certificate stored with the connection is replaced`() = testApplication {
        val admin = admin()
        val own = TestCertificates.server("127.0.0.1")
        FakeTlsServer(TestCertificates.serving(own), speaksPostgres = true).use { server ->
            val db = admin.addDatabase(connection = postgres(server.port, own.certificatePem()))
            assertFalse(admin.connectionTest(db.id).problem in aboutCertificates)
            server.assertGoneOnFrom()
            val replaced = postgres(server.port, stranger().certificatePem()).copy(password = "pg-secret")
            admin.putJson("/api/v1/databases/${db.id}", DatabaseRequest(db.name, DatabaseEngine.POSTGRESQL, replaced))
            assertEquals(ConnectionProblem.CERTIFICATE_NOT_TRUSTED, admin.connectionTest(db.id).problem)
            server.assertNothingCame()
        }
    }

    @Test
    fun `a refused server's chain is in the answer, and what it says to trust lets the server in`() = testApplication {
        val admin = admin()
        val own = TestCertificates.server("127.0.0.1")
        FakeTlsServer(TestCertificates.serving(own), speaksPostgres = true).use { server ->
            val db = admin.addDatabase(connection = postgres(server.port, null))
            val refused = admin.connectionTest(db.id)
            assertEquals(ConnectionProblem.CERTIFICATE_NOT_TRUSTED, refused.problem)
            val shown = refused.serverCertificates.single()
            assertEquals(own.certificate.sha256(), shown.sha256)
            assertEquals(listOf("127.0.0.1"), shown.names)
            assertTrue(shown.selfSigned)
            assertFalse(refused.serverCertificatesLeftOut)
            server.assertNothingCame()
            // The one click of the page: the certificate as it was shown goes into the connection (and so asks for the password again).
            val trusting = postgres(server.port, shown.pem).copy(password = "pg-secret")
            admin.putJson("/api/v1/databases/${db.id}", DatabaseRequest(db.name, DatabaseEngine.POSTGRESQL, trusting))
            val let = admin.connectionTest(db.id)
            assertFalse(let.problem in aboutCertificates)
            assertEquals(listOf(shown.sha256), let.serverCertificates.map { it.sha256 }, "a server that is let in shows it too")
            server.assertGoneOnFrom()
        }
    }

    @Test
    fun `a server whose own certificate is too large to be trusted shows no certificate, and the answer says that one was left out`() =
        testApplication {
            val admin = admin()
            val big = TestCertificates.server(*Array(400) { "a-very-long-name-for-a-host-number-$it.internal" })
            FakeTlsServer(TestCertificates.serving(big), speaksPostgres = true).use { server ->
                val db = admin.addDatabase(connection = postgres(server.port, null))
                val result = admin.connectionTest(db.id)
                assertEquals(ConnectionProblem.CERTIFICATE_NOT_TRUSTED, result.problem)
                assertEquals(emptyList(), result.serverCertificates)
                assertTrue(result.serverCertificatesLeftOut)
            }
        }

    @Test
    fun `a connection that never got as far as TLS shows no certificate`() = testApplication {
        val admin = admin()
        // Nothing listens on port 1.
        val db = admin.addDatabase(connection = postgres(1, null))
        val result = admin.connectionTest(db.id)
        assertEquals(ConnectionProblem.UNREACHABLE, result.problem)
        assertEquals(emptyList(), result.serverCertificates)
        assertFalse(result.serverCertificatesLeftOut)
    }

    // A real PostgreSQL with ssl=on, and its own certificate: the driver, our factory and a server that does what it says.

    @Test
    fun `a PostgreSQL with a certificate of its own is tested and imported once that certificate is given`() = testApplication {
        val admin = admin()
        val port = TlsPostgres.port
        fun connection(pem: String?) =
            connectionTo("127.0.0.1", port, "postgres", "postgres", TlsPostgres.PASSWORD, TlsMode.VERIFIED).copy(trustedCertificates = pem)

        val without = admin.addDatabase(connection = connection(null))
        assertEquals(ConnectionProblem.CERTIFICATE_NOT_TRUSTED, admin.connectionTest(without.id).problem, "nobody the JVM trusts vouches")
        val other = admin.addDatabase(connection = connection(stranger().certificatePem()))
        assertEquals(ConnectionProblem.CERTIFICATE_NOT_TRUSTED, admin.connectionTest(other.id).problem, "another certificate does not")

        val own = admin.addDatabase(connection = connection(TlsPostgres.certificate.certificatePem()))
        val tested = admin.connectionTest(own.id)
        assertTrue(tested.ok, "${tested.problem}")
        assertTrue(tested.schemas.isNotEmpty())
        assertEquals(SyncStatus.SUCCEEDED, admin.importOverConnection(own.id).run.status)
    }

    /** TLS that nobody checks, against a real server: the guard on the decrypted bytes lets an honest one through. */
    @Test
    fun `a real PostgreSQL over TLS that nobody checked is tested and read, with what the guard of its messages lets through`() {
        val connector = PostgresConnector()
        val target = ConnectionTarget(
            "127.0.0.1", TlsPostgres.port, "postgres", "postgres", TlsPostgres.PASSWORD, TlsMode.REQUIRED, emptyList(), false,
        )

        assertTrue(connector.test(target).schemas.isNotEmpty())
        assertTrue(connector.read(target).isNotEmpty())
    }

    /** `postgres` with `ssl=on`: the key has to belong to the account the server runs as, which a copy into the container does not do. */
    private object TlsPostgres {
        const val PASSWORD = "pg-in-a-test"
        private const val PORT = 5432
        private const val READABLE = 0b110_100_100
        private const val READY = ".*database system is ready to accept connections.*"
        private const val START = "mkdir -p /etc/pg-tls && cp /tls/server.pem /tls/server.key /etc/pg-tls/ && " +
            "chown postgres:postgres /etc/pg-tls/server.pem /etc/pg-tls/server.key && chmod 600 /etc/pg-tls/server.key && " +
            "exec docker-entrypoint.sh postgres -c ssl=on -c ssl_cert_file=/etc/pg-tls/server.pem -c ssl_key_file=/etc/pg-tls/server.key"

        private class Server : GenericContainer<Server>(DockerImageName.parse(PostgresTestSupport.IMAGE))

        /** For the address the tests connect to, signed by nobody. */
        val certificate: HeldCertificate = TestCertificates.server("127.0.0.1", "localhost")

        private val container: Server by lazy {
            Server().withEnv("POSTGRES_PASSWORD", PASSWORD).withExposedPorts(PORT).withTmpFs(PostgresTestSupport.DATA_TMPFS)
                .withCopyToContainer(Transferable.of(certificate.certificatePem(), READABLE), "/tls/server.pem")
                .withCopyToContainer(Transferable.of(certificate.privateKeyPkcs8Pem(), READABLE), "/tls/server.key")
                .withCreateContainerCmdModifier { it.withEntrypoint("sh", "-c", START) }
                // The server is started twice: the first one only sets itself up.
                .waitingFor(Wait.forLogMessage(READY, 2).withStartupTimeout(Duration.ofMinutes(3)))
                .apply {
                    start()
                    Runtime.getRuntime().addShutdownHook(Thread { stop() })
                }
        }

        val port: Int get() = container.firstMappedPort
    }
}
