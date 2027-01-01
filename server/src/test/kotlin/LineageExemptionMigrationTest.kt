package ch.nokillswit

import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import org.flywaydb.core.Flyway

/** V38 on a database, of its own, that holds decisions of every kind: only those whose source left the catalog go. */
class LineageExemptionMigrationTest {
    private fun Connection.names(sql: String): List<String> = createStatement().use { statement ->
        statement.executeQuery(sql).use { rows -> generateSequence { if (rows.next()) rows.getString(1) else null }.toList() }
    }

    @Test
    fun `V38 deletes the decisions whose source left the catalog with its database, and no other`() = onADatabaseOfItsOwn { db, url ->
        migrateTo(url, "37")
        db.createStatement().use { statement ->
            statement.execute("INSERT INTO classifications (key, name, category, color) VALUES ('pii', 'PII', 'OTHER', 'gray')")
            statement.execute(
                """INSERT INTO databases (name, engine, created_by, created_at, marked_as_deleted)
                   SELECT v.name, 'POSTGRESQL', u.id, 0, v.gone FROM (SELECT id FROM users LIMIT 1) u,
                          (VALUES ('kept', false), ('left', true)) v (name, gone)""",
            )
            val state = "CASE WHEN d.marked_as_deleted THEN 'DELETED' ELSE 'ACTIVE' END"
            for (level in listOf(
                "SELECT 'DATABASE', d.id, NULL, NULL, NULL, d.name, $state, 0, 0 FROM databases d",
                "SELECT 'SCHEMA', d.id, p.id, NULL, NULL, 's', $state, 0, 0 FROM databases d JOIN assets p ON p.database_id = d.id",
                """SELECT 'TABLE', d.id, p.id, p.id, NULL, 't', $state, 0, 0
                   FROM databases d JOIN assets p ON p.database_id = d.id AND p.kind = 'SCHEMA'""",
                """SELECT 'COLUMN', d.id, p.id, p.schema_id, p.id, d.name || '.' || v.name,
                          CASE WHEN d.marked_as_deleted THEN 'DELETED' ELSE v.state END, 0, 0
                   FROM databases d JOIN assets p ON p.database_id = d.id AND p.kind = 'TABLE',
                        (VALUES ('a', 'ACTIVE'), ('removed', 'REMOVED'), ('result', 'ACTIVE')) v (name, state)""",
            )) {
                statement.execute(
                    "INSERT INTO assets (kind, database_id, parent_id, schema_id, table_id, name, state, state_changed_at, created_at) " +
                        level,
                )
            }
            statement.execute(
                """INSERT INTO lineage_exemptions (to_id, from_id, classification_id, note, created_by, created_at)
                   SELECT r.id, s.id, c.id, s.name, u.id, 0 FROM assets r, assets s, classifications c, (SELECT id FROM users LIMIT 1) u
                   WHERE r.name = 'kept.result' AND s.kind = 'COLUMN' AND s.id <> r.id AND c.key = 'pii'""",
            )
        }
        val notes = "SELECT note FROM lineage_exemptions ORDER BY note"
        assertEquals(listOf("kept.a", "kept.removed", "left.a", "left.removed", "left.result"), db.names(notes))

        migrateTo(url, "38")

        assertEquals(listOf("kept.a", "kept.removed"), db.names(notes))
        assertEquals(emptyList(), db.names("SELECT event_type FROM asset_events"))
    }

    private fun migrateTo(url: String, version: String) {
        Flyway.configure()
            .dataSource(url, PostgresTestSupport.user, PostgresTestSupport.password)
            .locations("classpath:db/migration")
            .target(version)
            .load()
            .migrate()
    }

    private fun onADatabaseOfItsOwn(check: (Connection, String) -> Unit) {
        val name = "decisions_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        val url = PostgresTestSupport.jdbcUrl.replace("/hypatia_test", "/$name")
        DriverManager.getConnection(PostgresTestSupport.jdbcUrl, PostgresTestSupport.user, PostgresTestSupport.password).use { admin ->
            admin.createStatement().use { it.execute("CREATE DATABASE $name") }
            try {
                DriverManager.getConnection(url, PostgresTestSupport.user, PostgresTestSupport.password).use { check(it, url) }
            } finally {
                admin.createStatement().use { it.execute("DROP DATABASE $name WITH (FORCE)") }
            }
        }
    }
}
