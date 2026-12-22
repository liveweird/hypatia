package ch.nokillswit

import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ConnectionTarget
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import java.util.UUID
import okhttp3.tls.HeldCertificate
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.Transferable
import org.testcontainers.utility.DockerImageName

/** A MySQL or MariaDB server somebody catalogs, in a container of its own; started by the first test that asks for it. */
class MySqlSource private constructor(image: String, passwordVariable: String, private vararg val serverOptions: String) {
    private var started: Server? = null

    private class Server(image: String) : GenericContainer<Server>(DockerImageName.parse(image))

    /** Signed by an authority no JVM knows, for the name the tests connect to and for no other. */
    private val authority = HeldCertificate.Builder().certificateAuthority(0).build()
    private val certificate = HeldCertificate.Builder().signedBy(authority).addSubjectAlternativeName("localhost").build()

    /** What an administrator would paste to have a connection trust this server: its authority's certificate, or its own. */
    val authorityPem: String get() = authority.certificatePem()
    val certificatePem: String get() = certificate.certificatePem()

    private val container: Server by lazy {
        Server(image).withEnv(passwordVariable, ROOT_PASSWORD).withExposedPorts(PORT).withTmpFs(mapOf("/var/lib/mysql" to "rw"))
            .withCopyToContainer(Transferable.of(certificate.certificatePem(), READABLE), "/tls/server.pem")
            .withCopyToContainer(Transferable.of(certificate.privateKeyPkcs8Pem(), READABLE), "/tls/server.key")
            .withCommand("--ssl-cert=/tls/server.pem", "--ssl-key=/tls/server.key", *serverOptions)
            // The server is started twice: the first one only sets itself up, and names no port.
            .waitingFor(Wait.forLogMessage(".*port: $PORT .*", 1).withStartupTimeout(Duration.ofMinutes(3)))
            .apply {
                // Before it is started: one that failed to start is still to be stopped.
                started = this
                start()
                Runtime.getRuntime().addShutdownHook(Thread { stop() })
            }
    }

    /** Stops the server if it was started or tried to: a matrix of versions has one at a time. */
    fun stop() {
        started?.stop()
    }

    /** Where the server of the container is. */
    val host: String get() = container.host

    private fun admin(): Connection = DriverManager.getConnection(
        "jdbc:mariadb://${container.host}:${container.firstMappedPort}/?sslMode=trust", "root", ROOT_PASSWORD,
    )

    fun execute(vararg statements: String) {
        admin().use { connection -> connection.createStatement().use { statement -> statements.forEach(statement::execute) } }
    }

    /** How the server writes a view of [schema] that is made with this [query]. */
    fun definitionOf(schema: String, query: String): String = admin().use { connection ->
        connection.catalog = schema
        connection.createStatement().use { statement ->
            statement.execute("CREATE OR REPLACE VIEW v AS $query")
            statement.executeQuery("SELECT VIEW_DEFINITION FROM information_schema.VIEWS WHERE TABLE_SCHEMA = '$schema'").use {
                it.next()
                it.getString(1)
            }
        }
    }

    /** An account with [privileges] on everything, as an administrator would make for Hypatia. */
    fun createReader(privileges: String = "REFERENCES", plugin: String? = null): String =
        createReaderOf("$privileges ON *.*", plugin = plugin)

    /** An account with these [grants], each of something on something, and no other. [plugin] is the one its password goes by. */
    fun createReaderOf(vararg grants: String, plugin: String? = null): String {
        val name = "reader_" + UUID.randomUUID().toString().take(8)
        val identified = if (plugin == null) "IDENTIFIED BY" else "IDENTIFIED WITH $plugin BY"
        execute("CREATE USER '$name'@'%' $identified '$READER_PASSWORD'", *grants.map { "GRANT $it TO '$name'@'%'" }.toTypedArray())
        return name
    }

    fun target(
        username: String,
        password: String = READER_PASSWORD,
        tls: TlsMode = TlsMode.REQUIRED,
        schemas: List<String> = emptyList(),
        database: String = "sales",
        host: String = container.host,
        // The containers' certificates are their own and MySQL 8 asks for the password itself, so that REQUIRED needs the word here.
        // A test of the refusal says false.
        permitted: Boolean = true,
    ) = ConnectionTarget(host, container.firstMappedPort, database, username, password, tls, schemas, permitted)

    /** Runs [block] in a JVM that trusts the authority of this server. */
    fun <T> trusted(block: () -> T): T = jvmTrusting(authority.certificate).use { block() }

    /** The JVM trusts the authority of this server until the result is closed, for a test that suspends meanwhile. */
    fun trusting(): AutoCloseable = jvmTrusting(authority.certificate)

    companion object {
        private const val PORT = 3306
        private const val READABLE = 0b110_100_100
        private const val ROOT_PASSWORD = "root-in-a-test"
        const val READER_PASSWORD = "reader-secret; ok?&="

        /** MySQL 8.4 has `mysql_native_password` off; an account that proves its password this way is one a company may still have. */
        val MYSQL = MySqlSource(MySqlTestImages.MYSQL, "MYSQL_ROOT_PASSWORD", "--mysql-native-password=ON")
        val MARIADB = MySqlSource(MySqlTestImages.MARIADB, "MARIADB_ROOT_PASSWORD")

        /** A server of its own for [version]; the caller stops it. */
        fun of(version: MySqlTestImages.Version) = if (version.mariaDb) {
            MySqlSource(version.image, "MARIADB_ROOT_PASSWORD")
        } else {
            // The option does not exist where the plugin is gone.
            val options = if (version.nativePlugin) arrayOf("--mysql-native-password=ON") else emptyArray()
            MySqlSource(version.image, "MYSQL_ROOT_PASSWORD", *options)
        }
    }

    private var filled = false

    /** Two schemas with everything the connector reads, made once. */
    @Synchronized
    fun shop(): MySqlSource = apply {
        if (filled) return@apply
        execute(*SHOP)
        filled = true
    }
}

private val SHOP = arrayOf(
    "CREATE DATABASE sales",
    "CREATE DATABASE hr",
    """CREATE TABLE sales.customers (
         id INT UNSIGNED AUTO_INCREMENT PRIMARY KEY COMMENT 'Row id',
         email VARCHAR(64) NOT NULL,
         full_name VARCHAR(40) DEFAULT 'it''s',
         nothing VARCHAR(4) DEFAULT '',
         state ENUM('new','pa,id','a''b','c\\d') DEFAULT 'new',
         tags SET('x','y'),
         balance DECIMAL(10,2) DEFAULT 0,
         seen DATETIME(3) DEFAULT CURRENT_TIMESTAMP(3),
         flags BIT(5) DEFAULT b'101',
         note TEXT,
         digest VARBINARY(16) DEFAULT 'ab',
         email_lower VARCHAR(64) GENERATED ALWAYS AS (lower(email)) STORED,
         UNIQUE KEY uq_email (email),
         KEY ix_name (full_name(10), id),
         FULLTEXT KEY ft_note (note),
         CONSTRAINT ck_balance CHECK (full_name <> 'e\\ma''il' AND balance >= 0),
         CONSTRAINT ck_state CHECK (state IN ('new', 'old'))) COMMENT = 'Who buys'""",
    "CREATE TABLE hr.staff (id INT, team INT, PRIMARY KEY (team, id))",
    """CREATE TABLE sales.orders (
         id BIGINT PRIMARY KEY, customer_id INT UNSIGNED NOT NULL, team INT, staff INT,
         CONSTRAINT fk_customer FOREIGN KEY (customer_id) REFERENCES sales.customers (id),
         CONSTRAINT fk_staff FOREIGN KEY (team, staff) REFERENCES hr.staff (team, id))""",
    // The column is named in another case than it has.
    "CREATE TABLE sales.notes (Writer INT UNSIGNED, CONSTRAINT fk_writer FOREIGN KEY (writer) REFERENCES sales.customers (ID))",
    "CREATE TABLE sales.events (id INT, day INT) PARTITION BY RANGE (day) (PARTITION p0 VALUES LESS THAN (10), " +
        "PARTITION p1 VALUES LESS THAN MAXVALUE)",
    """CREATE VIEW sales.big AS
         SELECT o.id, c.email AS mail, 'it''s from `hr`.`nobody`' AS lit FROM sales.orders o JOIN sales.customers c ON c.id = o.customer_id
          WHERE o.staff IN (SELECT id FROM hr.staff) UNION SELECT e.id, NULL, '' FROM sales.events e""",
    "CREATE VIEW hr.bigger AS SELECT * FROM sales.big",
)
