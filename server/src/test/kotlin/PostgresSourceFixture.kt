package ch.nokillswit

import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ConnectionTarget
import java.net.URI
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID

/**
 * A database of its own inside the shared test container, standing in for "a PostgreSQL somebody catalogs". Created by the
 * superuser, dropped on [close]; every fixture has a fresh name so tests never see each other's schemas.
 */
class PostgresSource private constructor(val databaseName: String) : AutoCloseable {
    val host: String = hostAndPort().first
    val port: Int = hostAndPort().second

    /** A connection as the container's superuser to the fixture's database. */
    fun admin(): Connection = DriverManager.getConnection(
        "jdbc:postgresql://$host:$port/$databaseName",
        PostgresTestSupport.user,
        PostgresTestSupport.password,
    )

    fun execute(vararg statements: String) {
        admin().use { connection -> connection.createStatement().use { statement -> statements.forEach(statement::execute) } }
    }

    fun target(
        username: String = PostgresTestSupport.user,
        password: String = PostgresTestSupport.password,
        tls: TlsMode = TlsMode.DISABLED,
        schemas: List<String> = emptyList(),
        database: String = databaseName,
        hostName: String = host,
        portNumber: Int = port,
        permitted: Boolean = false,
    ) = ConnectionTarget(hostName, portNumber, database, username, password, tls, schemas, permitted)

    private val roles = mutableListOf<String>()

    /** A login role with its own password that may connect and read the catalog, as a person's read-only account would. */
    fun createReader(password: String): String {
        val role = "reader_" + databaseName.removePrefix("source_")
        maintenance { it.execute("CREATE ROLE $role LOGIN PASSWORD '$password'") }
        roles += role
        return role
    }

    override fun close() {
        maintenance { it.execute("DROP DATABASE IF EXISTS \"$databaseName\" WITH (FORCE)") }
        roles.forEach { role -> maintenance { it.execute("DROP ROLE IF EXISTS $role") } }
    }

    companion object {
        fun create(): PostgresSource {
            val name = "source_" + UUID.randomUUID().toString().replace("-", "").take(12)
            maintenance { it.execute("CREATE DATABASE \"$name\"") }
            return PostgresSource(name)
        }

        private fun maintenance(block: (java.sql.Statement) -> Unit) {
            val (host, port) = hostAndPort()
            DriverManager.getConnection(
                "jdbc:postgresql://$host:$port/postgres",
                PostgresTestSupport.user,
                PostgresTestSupport.password,
            ).use { connection -> connection.createStatement().use(block) }
        }

        private fun hostAndPort(): Pair<String, Int> {
            val uri = URI(PostgresTestSupport.jdbcUrl.removePrefix("jdbc:"))
            return uri.host to uri.port
        }
    }
}

/** What the connector tests read: two schemas, a domain, an enum, a partitioned table, views, keys and indexes of every kind. */
fun PostgresSource.buildStore() = execute(
    "CREATE SCHEMA sales",
    "COMMENT ON SCHEMA sales IS 'Sales data'",
    "CREATE SCHEMA hr",
    "CREATE DOMAIN sales.email AS varchar(120) CHECK (VALUE LIKE '%@%')",
    "CREATE TYPE sales.mood AS ENUM ('happy', 'sad')",
    "ALTER TYPE sales.mood ADD VALUE 'so-so' BEFORE 'sad'",
    "CREATE DOMAIN sales.good_mood AS sales.mood CHECK (VALUE <> 'sad')",
    "CREATE DOMAIN sales.better_mood AS sales.good_mood",
    """CREATE TABLE sales.moods (
         one sales.mood, many sales.mood[], good sales.good_mood, goods sales.good_mood[], better sales.better_mood, words text[])""",
    """CREATE TABLE sales.customers (
         id integer GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
         email sales.email NOT NULL UNIQUE,
         mood sales.mood,
         name varchar(50) DEFAULT 'anon',
         balance numeric(12,3),
         tags text[],
         flags bit(12),
         code char(3),
         full_name text GENERATED ALWAYS AS (name || '!') STORED,
         CONSTRAINT positive_balance CHECK (balance >= 0))""",
    "COMMENT ON TABLE sales.customers IS 'Who buys'",
    "COMMENT ON COLUMN sales.customers.email IS 'Contact address'",
    "CREATE UNIQUE INDEX customers_code_idx ON sales.customers (code) WHERE code IS NOT NULL",
    "CREATE INDEX customers_name_idx ON sales.customers (lower(name))",
    """CREATE TABLE sales.orders (
         id bigint PRIMARY KEY,
         customer_id integer NOT NULL REFERENCES sales.customers (id),
         placed timestamptz DEFAULT now())""",
    "CREATE TABLE sales.events (id bigint, day date, PRIMARY KEY (id, day)) PARTITION BY RANGE (day)",
    "CREATE TABLE sales.events_2024 PARTITION OF sales.events FOR VALUES FROM ('2024-01-01') TO ('2025-01-01')",
    """CREATE TABLE hr.staff (
         id integer, site integer, boss_id integer,
         PRIMARY KEY (id, site),
         FOREIGN KEY (boss_id, site) REFERENCES hr.staff (id, site))""",
    """CREATE TABLE hr.badge (
         id integer PRIMARY KEY, staff_id integer, site integer, customer_id integer REFERENCES sales.customers (id),
         FOREIGN KEY (staff_id, site) REFERENCES hr.staff (id, site))""",
    "CREATE VIEW sales.big_orders AS SELECT o.id, c.email FROM sales.orders o JOIN sales.customers c ON c.id = o.customer_id",
    "CREATE MATERIALIZED VIEW sales.order_counts AS SELECT customer_id, count(*) AS n FROM sales.orders GROUP BY 1",
    "CREATE EXTENSION postgres_fdw",
    "CREATE SERVER elsewhere FOREIGN DATA WRAPPER postgres_fdw OPTIONS (host 'localhost', dbname 'nowhere')",
    "CREATE FOREIGN TABLE sales.remote_items (id integer) SERVER elsewhere",
    "CREATE EXTENSION pg_stat_statements",
    "ANALYZE sales.customers",
)
