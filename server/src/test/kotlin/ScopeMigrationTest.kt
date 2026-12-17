package ch.nokillswit

import java.sql.DriverManager
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.flywaydb.core.Flyway

/**
 * V12 on a database that already has keys of both scopes, in a schema of its own: they keep their scopes (no row is rewritten) and
 * the CHECK that replaces V5's admits the third. `MigrationChecksumTest` pins the file; this pins what it does to data.
 */
class ScopeMigrationTest {
    @Test
    fun `V12 keeps the keys that exist and admits the trusted scope`() {
        val schema = "scope_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        DriverManager.getConnection(PostgresTestSupport.jdbcUrl, PostgresTestSupport.user, PostgresTestSupport.password).use { db ->
            db.createStatement().use { it.execute("CREATE SCHEMA $schema") }
            fun migrateTo(version: String) = Flyway.configure()
                .dataSource(PostgresTestSupport.jdbcUrl, PostgresTestSupport.user, PostgresTestSupport.password)
                .schemas(schema)
                .locations("classpath:db/migration")
                .target(version)
                .load()
                .migrate()
            try {
                migrateTo("11")
                db.createStatement().use { statement ->
                    statement.execute("SET search_path TO $schema")
                    // The seeded administrator is the owner of both keys and the service account of the write one.
                    statement.execute(
                        """INSERT INTO integration_clients (name, key_hash, created_by, created_at, scope, service_user_id)
                           SELECT 'reader', 'hash-read', id, 0, 'read', NULL FROM users LIMIT 1""",
                    )
                    statement.execute(
                        """INSERT INTO integration_clients (name, key_hash, created_by, created_at, scope, service_user_id)
                           SELECT 'writer', 'hash-write', id, 0, 'write', id FROM users LIMIT 1""",
                    )
                }

                migrateTo("12")

                db.createStatement().use { statement ->
                    val scopes = statement.executeQuery("SELECT name, scope FROM integration_clients ORDER BY name").use { rows ->
                        generateSequence { if (rows.next()) rows.getString(1) to rows.getString(2) else null }.toList()
                    }
                    assertEquals(listOf("reader" to "read", "writer" to "write"), scopes, "no row is rewritten")
                    statement.execute("UPDATE integration_clients SET scope = 'trusted' WHERE name = 'writer'")
                    val constraints = statement.executeQuery(
                        "SELECT conname FROM pg_constraint WHERE conrelid = 'integration_clients'::regclass AND contype = 'c'",
                    ).use { rows -> generateSequence { if (rows.next()) rows.getString(1) else null }.toSet() }
                    assertEquals(
                        setOf("ck_integration_clients_scope", "ck_integration_clients_write_needs_service_user"),
                        constraints,
                        "V5's unnamed CHECK is replaced, the one about the service account stays",
                    )
                    val refused = assertFailsWith<java.sql.SQLException> {
                        statement.execute("UPDATE integration_clients SET scope = 'suggest' WHERE name = 'writer'")
                    }
                    assertTrue("ck_integration_clients_scope" in refused.message.orEmpty(), refused.message)
                }
            } finally {
                db.createStatement().use { it.execute("DROP SCHEMA $schema CASCADE") }
            }
        }
    }
}
