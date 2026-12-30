package ch.nokillswit

import ch.nokillswit.suggestions.soundSuggestion
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.sql.Statement
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.flywaydb.core.Flyway

/**
 * V32 on a database whose queue already holds a suggestion of every earlier kind, in a database of its own: every row stays as it was
 * and valid (the new columns are NULL in all of them), and the two rules it adds refuse what a suggested reference may not be. V33 and
 * V34 the same way: a waiting reference keeps no entity, and only a suggestion to add one may keep one, with its era.
 * `MigrationChecksumTest` pins the files; this pins what they do to data.
 */
class ReferenceSuggestionMigrationTest {
    private fun Connection.rows(sql: String): List<List<String?>> = createStatement().use { statement ->
        statement.executeQuery(sql).use { rows ->
            val width = rows.metaData.columnCount
            generateSequence { if (rows.next()) (1..width).map { rows.getString(it) } else null }.toList()
        }
    }

    private fun Statement.refused(constraint: String, sql: String) {
        val message = assertFailsWith<SQLException>(sql) { execute(sql) }.message.orEmpty()
        assertTrue(constraint in message, "$sql was refused by something else than $constraint: $message")
    }

    /** One pending row about the asset `shop`: [columns] and their [values], both SQL. */
    private fun insertSql(kind: String, action: String, subject: String, columns: String, values: String) =
        """INSERT INTO suggestions (client_id, suggested_by, asset_id, asset_path, status, created_at, kind, action, subject, $columns)
           SELECT c.id, c.service_user_id, a.id, 'shop', 'PENDING', 1, '$kind', '$action', '$subject', $values
           FROM integration_clients c, assets a WHERE a.name = 'shop' AND c.name = 'writer'"""

    private fun referenceSql(
        action: String,
        subject: String,
        kind: String = "'SAME'",
        blueprint: String = "'service'",
        identifier: String = "'payments'",
        reference: String = "NULL",
    ) = insertSql(
        "REFERENCE", action, subject, "toadie_kind, toadie_blueprint, toadie_identifier, reference_id",
        "$kind, $blueprint, $identifier, $reference",
    )

    @Test
    fun `V32 keeps a suggestion of every earlier kind as it was and adds the reference with its two rules`() =
        onADatabaseOfItsOwn { db, url ->
            migrateTo(url, "31")
            db.createStatement().use(::suggestOneOfEachKind)
            val all = "SELECT to_jsonb(s) - 'toadie_kind' - 'toadie_blueprint' - 'toadie_identifier' - 'reference_id' " +
                "FROM suggestions s ORDER BY id"
            val before = db.rows(all)
            assertEquals(6, before.size)

            migrateTo(url, "32")

            assertEquals(before, db.rows(all))
            assertEquals(
                listOf(listOf<String?>(null, null, null, null)),
                db.rows("SELECT DISTINCT toadie_kind, toadie_blueprint, toadie_identifier, reference_id FROM suggestions"),
                "no row has a reference",
            )
            db.createStatement().use { statement ->
                acceptsReferences(statement)
                refusesWrongShapes(statement)
                refusesAReferenceOnAnotherKind(statement)
            }
        }

    @Test
    fun `V33 and V34 keep every suggestion as it was, without an entity, which only a suggestion to add a reference may keep`() =
        onADatabaseOfItsOwn { db, url ->
            migrateTo(url, "32")
            db.createStatement().use { statement ->
                suggestOneOfEachKind(statement)
                statement.execute(referenceSql("ADD", "ref:SAME:1"))
                statement.execute(referenceSql("REMOVE", "unref:7", reference = "7"))
            }
            val all = "SELECT to_jsonb(s) - 'toadie_id' - 'toadie_ids_era' FROM suggestions s ORDER BY id"
            val before = db.rows(all)
            assertEquals(8, before.size)

            migrateTo(url, "34")

            assertEquals(before, db.rows(all))
            val kept = db.rows("SELECT DISTINCT toadie_id, toadie_ids_era FROM suggestions")
            assertEquals(listOf(listOf<String?>(null, null)), kept, "nothing is filled in")
            assertEquals(listOf(listOf<String?>("1")), db.rows("SELECT ids_era FROM toadie_status"))
            db.createStatement().use { statement ->
                val added = "subject = 'ref:SAME:1'"
                statement.execute("UPDATE suggestions SET toadie_id = 4294967295, toadie_ids_era = 1 WHERE $added")
                val rule = "ck_suggestions_reference_entity"
                statement.refused(rule, "UPDATE suggestions SET toadie_id = NULL WHERE $added")
                statement.refused(rule, "UPDATE suggestions SET toadie_ids_era = NULL WHERE $added")
                for (other in listOf("kind = 'DESCRIPTION'", "kind = 'LINK'", "kind = 'OWNER'", "subject = 'unref:7'")) {
                    statement.refused(rule, "UPDATE suggestions SET toadie_id = 1, toadie_ids_era = 1 WHERE $other")
                }
            }
        }

    @Test
    fun `a kind of reference that nobody knows makes a suggestion unsound, and none does not`() {
        // Over a row made here: the table lets only a REFERENCE row have such a kind.
        fun sound(toadieKind: String): String? =
            DriverManager.getConnection(PostgresTestSupport.jdbcUrl, PostgresTestSupport.user, PostgresTestSupport.password).use { db ->
                db.rows(
                    "SELECT ${soundSuggestion("s")} FROM (SELECT 'LINK' AS kind, 'ADD' AS action, NULL::text AS origin, " +
                        "NULL::text AS link_kind, NULL::text AS transformation, $toadieKind::text AS toadie_kind) s",
                ).single().single()
            }
        assertEquals(listOf<String?>("t", "t", "t", "f"), listOf("NULL", "'SAME'", "'USED_BY'", "'same'").map(::sound))
    }

    private fun suggestOneOfEachKind(statement: Statement) {
        statement.execute(
            "INSERT INTO databases (name, engine, created_by, created_at) SELECT 'shop', 'POSTGRESQL', id, 0 FROM users LIMIT 1",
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
        statement.execute("INSERT INTO owners (key, name) VALUES ('team-a', 'Team A')")
        statement.execute(
            """INSERT INTO integration_clients (name, key_hash, created_by, created_at, scope, service_user_id)
               SELECT 'writer', 'hash-write', id, 0, 'write', id FROM users LIMIT 1""",
        )
        val schema = "(SELECT id FROM assets WHERE name = 'shop2')"
        listOf(
            insertSql("DESCRIPTION", "SET", "description", "text_value, base_hash", "'Words', 'x'"),
            insertSql("ORIGIN", "SET", "origin", "origin, base_hash", "'MANUAL_INPUT', 'x'"),
            insertSql("ORIGIN_NOTE", "CLEAR", "originNote", "base_hash", "'x'"),
            insertSql(
                "CLASSIFICATION", "ADD", "classification:1", "classification_id", "(SELECT id FROM classifications WHERE key = 'pii')",
            ),
            insertSql("LINK", "ADD", "link:REFERENCES:2", "link_kind, target_id, target_path", "'REFERENCES', $schema, 'shop2'"),
            insertSql("OWNER", "SET", "owner", "owner_id, base_hash", "(SELECT id FROM owners WHERE key = 'team-a'), 'x'"),
        ).forEach { statement.execute(it) }
    }

    private fun acceptsReferences(statement: Statement) {
        // The names as long as a reference may have them, and the longest subject.
        val longest = "ref:USED_BY:${"0".repeat(32)}"
        statement.execute(referenceSql("ADD", longest, "'USED_BY'", "repeat('b', 100)", "repeat('i', 200)"))
        statement.execute(referenceSql("ADD", "ref:SAME:1"))
        // No foreign key: the reference may be gone by now.
        statement.execute(referenceSql("REMOVE", "unref:999999", reference = "999999"))
        // The rule of one pending row per key and fact covers a reference like any other.
        statement.refused("uq_suggestions_pending_fact", referenceSql("ADD", "ref:SAME:1"))
    }

    private fun refusesWrongShapes(statement: Statement) = listOf(
        referenceSql("ADD", "r1", kind = "NULL"),
        referenceSql("ADD", "r2", blueprint = "NULL"),
        referenceSql("ADD", "r3", identifier = "NULL"),
        referenceSql("REMOVE", "r4", kind = "NULL", reference = "7"),
        referenceSql("REMOVE", "r5", blueprint = "NULL", reference = "7"),
        referenceSql("REMOVE", "r6", identifier = "NULL", reference = "7"),
        referenceSql("ADD", "r7", reference = "7"),
        referenceSql("REMOVE", "r8"),
    ).forEach { statement.refused("ck_suggestions_reference_shape", it) }

    private fun refusesAReferenceOnAnotherKind(statement: Statement) {
        for (kind in listOf("DESCRIPTION", "ORIGIN", "ORIGIN_NOTE", "CLASSIFICATION", "LINK", "OWNER")) {
            for (value in listOf("toadie_kind = 'SAME'", "toadie_blueprint = 'service'", "toadie_identifier = 'pay'", "reference_id = 7")) {
                statement.refused("ck_suggestions_reference_only", "UPDATE suggestions SET $value WHERE kind = '$kind'")
            }
        }
    }

    private fun migrateTo(url: String, version: String) {
        Flyway.configure()
            .dataSource(url, PostgresTestSupport.user, PostgresTestSupport.password)
            .locations("classpath:db/migration")
            .target(version)
            .load()
            .migrate()
    }

    /** V21 puts a function in `public`, which a second schema of the shared database could not have again. */
    private fun onADatabaseOfItsOwn(check: (Connection, String) -> Unit) {
        val name = "references_${UUID.randomUUID().toString().replace("-", "").take(10)}"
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
