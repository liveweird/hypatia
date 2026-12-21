package ch.nokillswit

import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.flywaydb.core.Flyway

/**
 * V23 on a database whose queue already holds a suggestion of every earlier kind, in a schema of its own: every row stays as it was
 * and valid (the new column is NULL in all of them), and the two rules it adds refuse what an owner suggestion may not be.
 * `MigrationChecksumTest` pins the file; this pins what it does to data.
 */
class OwnerSuggestionMigrationTest {
    private fun Connection.rows(sql: String): List<List<String?>> = createStatement().use { statement ->
        statement.executeQuery(sql).use { rows ->
            val width = rows.metaData.columnCount
            generateSequence { if (rows.next()) (1..width).map { rows.getString(it) } else null }.toList()
        }
    }

    private fun insertSql(subject: String, action: String, owner: String?) =
        """INSERT INTO suggestions (client_id, suggested_by, asset_id, asset_path, kind, action, subject, owner_id, status, created_at)
           SELECT c.id, c.service_user_id, a.id, 'shop', 'OWNER', '$action', '$subject', ${owner ?: "NULL"}, 'PENDING', 7
           FROM integration_clients c, assets a WHERE a.name = 'shop' AND c.name = 'writer'"""

    @Test
    fun `V23 keeps a suggestion of every earlier kind as it was and adds the owner with its two rules`() {
        // A database of its own: V21 puts a function in `public`, which a second schema of the shared database could not have again.
        val name = "owners_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        val url = PostgresTestSupport.jdbcUrl.replace("/hypatia_test", "/$name")
        DriverManager.getConnection(PostgresTestSupport.jdbcUrl, PostgresTestSupport.user, PostgresTestSupport.password).use { admin ->
            admin.createStatement().use { it.execute("CREATE DATABASE $name") }
            try {
                DriverManager.getConnection(url, PostgresTestSupport.user,
                    PostgresTestSupport.password).use { db -> migrateAndCheck(db, url) }
            } finally {
                admin.createStatement().use { it.execute("DROP DATABASE $name WITH (FORCE)") }
            }
        }
    }

    private fun migrateAndCheck(db: Connection, url: String) {
        fun migrateTo(version: String) = Flyway.configure()
            .dataSource(url, PostgresTestSupport.user, PostgresTestSupport.password)
            .locations("classpath:db/migration")
            .target(version)
            .load()
            .migrate()
        migrateTo("22")
        db.createStatement().use { statement ->
            statement.execute(
                """INSERT INTO databases (name, engine, created_by, created_at)
                   SELECT 'shop', 'POSTGRESQL', id, 0 FROM users LIMIT 1""",
            )
            statement.execute(
                """INSERT INTO assets (kind, database_id, name, state_changed_at, created_at)
                   SELECT 'DATABASE', id, 'shop', 0, 0 FROM databases LIMIT 1""",
            )
            statement.execute(
                """INSERT INTO assets (kind, database_id, parent_id, name, state_changed_at, created_at)
                   SELECT 'SCHEMA', database_id, id, 'shop2', 0, 0 FROM assets WHERE name = 'shop'""",
            )
            statement.execute("INSERT INTO classifications (key, name, category, color) VALUES ('pii', 'PII', 'OTHER', 'gray')")
            statement.execute(
                """INSERT INTO integration_clients (name, key_hash, created_by, created_at, scope, service_user_id)
                   SELECT 'writer', 'hash-write', id, 0, 'write', id FROM users LIMIT 1""",
            )
            // One pending row of each kind that existed.
            val head = "INSERT INTO suggestions (client_id, suggested_by, asset_id, asset_path, kind, action, subject, "
            val tail = "status, created_at) SELECT c.id, c.service_user_id, a.id, 'shop', "
            val from = " FROM integration_clients c, assets a WHERE a.name = 'shop' AND c.name = 'writer'"
            statement.execute("${head}text_value, base_hash, $tail'DESCRIPTION', 'SET', 'description', 'Words', 'x', 'PENDING', 1$from")
            statement.execute("${head}origin, base_hash, $tail'ORIGIN', 'SET', 'origin', 'MANUAL_INPUT', 'x', 'PENDING', 2$from")
            statement.execute("${head}text_value, base_hash, $tail'ORIGIN_NOTE', 'CLEAR', 'originNote', NULL, 'x', 'PENDING', 3$from")
            statement.execute(
                "${head}classification_id, $tail'CLASSIFICATION', 'ADD', 'classification:1', " +
                    "(SELECT id FROM classifications LIMIT 1), 'PENDING', 4$from",
            )
            statement.execute(
                "${head}link_kind, target_id, target_path, $tail'LINK', 'ADD', 'link:REFERENCES:2', 'REFERENCES', " +
                    "(SELECT id FROM assets WHERE name = 'shop2'), 'shop2', 'PENDING', 5$from",
            )
        }
        val before = db.rows("SELECT id, kind, action, subject, status, text_value, origin, base_hash FROM suggestions ORDER BY id")
        assertEquals(5, before.size)

        migrateTo("23")

        assertEquals(before,
            db.rows("SELECT id, kind, action, subject, status, text_value, origin, base_hash FROM suggestions ORDER BY id"))
        assertEquals(listOf(listOf<String?>(null)), db.rows("SELECT DISTINCT owner_id FROM suggestions"), "no row has an owner")
        db.createStatement().use { statement ->
            statement.execute("INSERT INTO owners (key, name) VALUES ('team-a', 'Team A')")
            fun insertOwner(subject: String, action: String, owner: String?): Unit = statement.execute(
                """INSERT INTO suggestions (client_id, suggested_by, asset_id, asset_path, kind, action, subject, owner_id,
                                             base_hash, status, created_at)
                   SELECT c.id, c.service_user_id, a.id, 'shop', 'OWNER', '$action', '$subject', ${owner ?: "NULL"}, 'x', 'PENDING', 6
                   FROM integration_clients c, assets a WHERE a.name = 'shop' AND c.name = 'writer'""",
            ).let {}
            fun refused(sql: String): String = assertFailsWith<SQLException> { statement.execute(sql) }.message.orEmpty()
            val team = "(SELECT id FROM owners WHERE key = 'team-a')"

            insertOwner("owner", "SET", team)
            insertOwner("owner-of-another", "CLEAR", null)

            // A suggestion that sets an owner has one, and one that takes it away has none; no other kind has one.
            assertTrue("ck_suggestions_owner_sets_one" in refused(insertSql("o3", "SET", null)))
            assertTrue("ck_suggestions_owner_sets_one" in refused(insertSql("o4", "CLEAR", team)))
            assertTrue(
                "ck_suggestions_owner_only_for_owner" in refused("UPDATE suggestions SET owner_id = $team WHERE kind = 'DESCRIPTION'"),
            )
            assertTrue(
                "suggestions_owner_id_fkey" in refused("UPDATE suggestions SET owner_id = 999999 WHERE kind = 'OWNER' AND action = 'SET'"),
            )
            // The rule of one pending row per key and fact covers the owner like any other.
            assertTrue("uq_suggestions_pending_fact" in refused(insertSql("owner", "SET", team)))
        }
        assertNull(db.rows("SELECT owner_id FROM suggestions WHERE kind = 'LINK'").single().single(), "the other kinds still have none")
    }
}
