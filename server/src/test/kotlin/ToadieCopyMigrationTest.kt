package ch.nokillswit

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
 * V27 on a database whose assets already have references to Toadie, in a database of its own: every reference stays as it was, with no
 * `toadie_id`, and the tables of the copy refuse what the copy may not hold. V28 on a copy that has a state: it stays, and the one
 * row of the connection refuses what may not be stored. V29 on a connection that was set: it stays as it was and takes the relations
 * that mean use. V30 on a list of owners: every owner stays as it was, untied, and a tie holds one of its three states.
 * `MigrationChecksumTest` pins the files; this pins what they do to data.
 */
class ToadieCopyMigrationTest {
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

    @Test
    fun `V27 keeps every reference and adds the copy of Toadie with its rules`() = onADatabaseOfItsOwn(::migrateAndCheck)

    @Test
    fun `V28 keeps the state of the reading and adds one connection with its rules`() = onADatabaseOfItsOwn { db, url ->
        migrateTo(url, "27")
        db.createStatement().use { statement ->
            statement.execute(
                "UPDATE toadie_status SET last_success_at = 1, last_attempt_at = 2, problem = 'TIMEOUT', " +
                    "held_back = 'REVISION_WENT_BACK', revision_hold_covered = TRUE, revision = 9, " +
                    "source_address_sha256 = repeat('a', 64), entity_count = 3, reading = 5, claimed_until = 7, next_reading_at = 8",
            )
        }
        val status = "SELECT id, last_success_at, last_attempt_at, problem, held_back, revision_hold_covered, revision, " +
            "source_address_sha256, entity_count, reading, claimed_until, next_reading_at FROM toadie_status"
        val before = db.rows(status)

        migrateTo(url, "28")

        assertEquals(before, db.rows(status))
        assertEquals(listOf(listOf<String?>("0")), db.rows("SELECT connection_revision FROM toadie_status"))
        db.createStatement().use { statement -> checkConnection(db, statement) }
    }

    @Test
    fun `V29 keeps a set connection, gives it Toadie's relations of use and bounds them`() = onADatabaseOfItsOwn { db, url ->
        migrateTo(url, "28")
        db.createStatement().use { statement ->
            statement.execute(
                "UPDATE toadie_connection SET base_url = 'https://toadie.example', browser_url = 'https://links.example', " +
                    "api_key_enc = 'sealed', enabled = TRUE, refresh_seconds = 60, revision = 4, updated_at = 5",
            )
        }
        val row = "SELECT id, base_url, browser_url, api_key_enc, enabled, refresh_seconds, revision, updated_at, updated_by " +
            "FROM toadie_connection"
        val before = db.rows(row)

        migrateTo(url, "29")

        assertEquals(before, db.rows(row))
        val usage = "SELECT usage_relations FROM toadie_connection"
        assertEquals(listOf(listOf<String?>("{uses,produces_datasets,consumes_datasets}")), db.rows(usage))
        db.createStatement().use { statement -> checkUsageRelations(db, statement) }
    }

    @Test
    fun `V30 keeps every owner untied and refuses a tie that is half set aside`() = onADatabaseOfItsOwn { db, url ->
        migrateTo(url, "29")
        db.createStatement().use { statement ->
            statement.execute(
                "INSERT INTO owners (key, name, contact, description, marked_as_deleted) VALUES " +
                    "('payments', 'Payments', '#pay', 'Words', FALSE), ('retail', 'Retail', NULL, NULL, FALSE), " +
                    "('old', 'Old', NULL, NULL, TRUE)",
            )
        }
        val owners = "SELECT id, key, name, contact, description, marked_as_deleted FROM owners ORDER BY id"
        val before = db.rows(owners)
        assertEquals(3, before.size)

        migrateTo(url, "30")

        assertEquals(before, db.rows(owners))
        assertEquals(
            listOf(listOf<String?>(null, null, null, null)),
            db.rows(
                "SELECT DISTINCT toadie_team_id, toadie_team_last_id, toadie_team_last_identifier, toadie_team_last_title " +
                    "FROM owners",
            ),
        )
        db.createStatement().use(::checkTies)
    }

    /** Untied, tied, or set aside with the id, the identifier and the title; one team is one owner's while it is tied. */
    private fun checkTies(statement: Statement) {
        fun set(values: String, key: String = "payments") = "UPDATE owners SET $values WHERE key = '$key'"
        val names = "toadie_team_last_identifier = 'pay', toadie_team_last_title = ''"
        val state = "ck_owners_toadie_team"

        statement.execute(set("toadie_team_id = 7"))
        statement.refused("uq_owners_toadie_team", set("toadie_team_id = 7", "retail"))
        listOf(
            "toadie_team_id = 0", "toadie_team_id = 4294967296", "toadie_team_last_id = 7, $names",
            "toadie_team_id = NULL, toadie_team_last_id = 7", "toadie_team_id = NULL, $names",
            "toadie_team_id = NULL, toadie_team_last_id = 7, toadie_team_last_identifier = 'pay'",
            "toadie_team_id = NULL, toadie_team_last_id = 7, toadie_team_last_title = ''",
            "toadie_team_last_title = 'alone'", "toadie_team_id = NULL, toadie_team_last_id = 0, $names",
            "toadie_team_id = NULL, toadie_team_last_id = 4294967296, $names",
        ).forEach { statement.refused(state, set(it)) }
        statement.execute(set("toadie_team_id = 4294967295"))
        statement.execute(
            set(
                "toadie_team_id = NULL, toadie_team_last_id = 7, toadie_team_last_identifier = '${"i".repeat(200)}', " +
                    "toadie_team_last_title = '${"t".repeat(200)}'",
            ),
        )
        // A set aside tie is in nobody's way.
        statement.execute(set("toadie_team_id = 7", "retail"))
        // Nor is a deleted owner's.
        statement.execute(set("toadie_team_id = 8", "old"))
        statement.execute(set("toadie_team_id = 8", "retail"))
    }

    private fun checkUsageRelations(db: Connection, statement: Statement) {
        fun set(values: String) = "UPDATE toadie_connection SET usage_relations = $values"
        fun names(count: Int) = "ARRAY(SELECT 'r' || i FROM generate_series(1, $count) i)"
        val bounds = "ck_toadie_connection_usage_relations"

        statement.execute(set("'{}'"))
        statement.execute(set(names(20)))
        statement.refused(bounds, set(names(21)))
        statement.refused(bounds, set("ARRAY['uses', NULL]"))
        statement.refused(bounds, set("ARRAY[NULL]::text[]"))
        statement.refused("usage_relations", set("NULL"))
        statement.execute(set("DEFAULT"))
        assertEquals(
            listOf(listOf<String?>("{uses,produces_datasets,consumes_datasets}")),
            db.rows("SELECT usage_relations FROM toadie_connection"),
        )
    }

    private fun checkConnection(db: Connection, statement: Statement) {
        assertEquals(
            listOf(listOf("1", null, null, null, "f", "300", "0", null, null)),
            db.rows(
                "SELECT id, base_url, browser_url, api_key_enc, enabled, refresh_seconds, revision, updated_at, updated_by " +
                    "FROM toadie_connection",
            ),
        )
        statement.refused("toadie_connection_pkey", "INSERT INTO toadie_connection (id) VALUES (1)")
        statement.refused("toadie_connection_id_check", "INSERT INTO toadie_connection (id) VALUES (2)")
        fun set(values: String) = "UPDATE toadie_connection SET $values"

        val enabled = "ck_toadie_connection_enabled"
        statement.refused(enabled, set("enabled = TRUE"))
        statement.refused(enabled, set("enabled = TRUE, base_url = 'https://toadie.example'"))
        statement.refused("ck_toadie_connection_key", set("api_key_enc = 'sealed'"))
        statement.execute(set("enabled = TRUE, base_url = 'https://toadie.example', api_key_enc = 'sealed'"))
        statement.execute(set("enabled = FALSE"))
        statement.refused("ck_toadie_connection_key", set("base_url = NULL"))

        val interval = "toadie_connection_refresh_seconds_check"
        statement.refused(interval, set("refresh_seconds = 0"))
        statement.refused(interval, set("refresh_seconds = 3601"))
        statement.execute(set("refresh_seconds = 1"))
        statement.execute(set("refresh_seconds = 3600"))
        statement.refused("toadie_connection_revision_check", set("revision = -1"))
        statement.refused("toadie_connection_updated_by_fkey", set("updated_by = 999999"))
        statement.refused("connection_revision", "UPDATE toadie_status SET connection_revision = NULL")
    }

    /** A database of its own: V21 puts a function in `public`, which a second schema of the shared database could not have again. */
    private fun onADatabaseOfItsOwn(test: (Connection, String) -> Unit) {
        val name = "toadie_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        val url = PostgresTestSupport.jdbcUrl.replace("/hypatia_test", "/$name")
        DriverManager.getConnection(PostgresTestSupport.jdbcUrl, PostgresTestSupport.user, PostgresTestSupport.password).use { admin ->
            admin.createStatement().use { it.execute("CREATE DATABASE $name") }
            try {
                DriverManager.getConnection(url, PostgresTestSupport.user, PostgresTestSupport.password).use { db -> test(db, url) }
            } finally {
                admin.createStatement().use { it.execute("DROP DATABASE $name WITH (FORCE)") }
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

    private fun migrateAndCheck(db: Connection, url: String) {
        migrateTo(url, "26")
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
                """INSERT INTO asset_toadie_references (asset_id, kind, blueprint, identifier, note, created_by, created_at)
                   SELECT a.id, 'SAME', 'Service', 'Orders-DB', 'as typed', u.id, 5 FROM assets a, users u LIMIT 1""",
            )
            statement.execute(
                """INSERT INTO asset_toadie_references (asset_id, kind, blueprint, identifier, note, created_by, created_at)
                   SELECT a.id, 'USED_BY', 'service', 'checkout', NULL, u.id, 6 FROM assets a, users u LIMIT 1""",
            )
        }
        val columns = "id, asset_id, kind, blueprint, identifier, note, created_by, created_at"
        val before = db.rows("SELECT $columns FROM asset_toadie_references ORDER BY id")
        assertEquals(2, before.size)

        migrateTo(url, "27")

        assertEquals(before, db.rows("SELECT $columns FROM asset_toadie_references ORDER BY id"))
        assertEquals(
            listOf(listOf<String?>(null, null, null, null, null)),
            db.rows(
                "SELECT DISTINCT toadie_id, toadie_last_id, toadie_last_blueprint, toadie_last_identifier, toadie_last_title " +
                    "FROM asset_toadie_references",
            ),
        )
        db.createStatement().use { statement ->
            checkStatus(db, statement)
            checkEntities(statement)
            checkTeamsAndRelations(db, statement)
            checkStaging(db, statement)
            checkReferences(db, statement)
        }
    }

    /** Never found, found, or set aside with the id, both names and the title; nothing in between. */
    private fun checkStates(statement: Statement, reference: (String, Long?, String) -> String) {
        statement.execute(reference("states", 7, "SAME"))
        val state = "ck_asset_toadie_references_state"
        fun set(value: String) = "UPDATE asset_toadie_references SET $value WHERE identifier = 'states'"
        val names = "toadie_last_blueprint = 'service', toadie_last_identifier = 'orders'"
        val kept = "$names, toadie_last_title = ''"
        val id = "toadie_id = NULL, toadie_last_id = 7"
        listOf(
            "toadie_id = 0", "toadie_id = 4294967296", "toadie_last_id = 7, $kept", "toadie_id = NULL, toadie_last_id = 7",
            "toadie_id = NULL, $kept", "$id, toadie_last_blueprint = 'service', toadie_last_title = ''",
            "$id, toadie_last_identifier = 'orders', toadie_last_title = ''", "$id, $names",
            "toadie_last_title = 'alone'", "toadie_id = NULL, toadie_last_id = 0, $kept",
            "toadie_id = NULL, toadie_last_id = 4294967296, $kept",
        ).forEach { statement.refused(state, set(it)) }
        statement.execute(set("toadie_id = 4294967295"))
        statement.execute(
            set(
                "toadie_id = NULL, toadie_last_id = 1, toadie_last_blueprint = '${"b".repeat(100)}', " +
                    "toadie_last_identifier = '${"i".repeat(200)}', toadie_last_title = '${"t".repeat(200)}'",
            ),
        )
        // A set aside one is in nobody's way, another set aside one included.
        statement.execute(reference("states", null, "SAME"))
        statement.execute(set("toadie_last_id = 1, $kept, toadie_id = NULL"))
    }

    private fun checkStatus(db: Connection, statement: Statement) {
        assertEquals(
            listOf(listOf("1", null, null, null, null, "f", null, null, "0", "0", null, "0")),
            db.rows(
                "SELECT id, last_success_at, last_attempt_at, problem, held_back, revision_hold_covered, revision, " +
                    "source_address_sha256, entity_count, reading, claimed_until, next_reading_at FROM toadie_status",
            ),
        )
        statement.refused("toadie_status_pkey", "INSERT INTO toadie_status (id) VALUES (1)")
        statement.refused("toadie_status_id_check", "INSERT INTO toadie_status (id) VALUES (2)")
        statement.refused("toadie_status_revision_check", "UPDATE toadie_status SET revision = -1")
        statement.refused("toadie_status_entity_count_check", "UPDATE toadie_status SET entity_count = -1")
        // A code of the application's, which may grow: the database takes any.
        statement.execute("UPDATE toadie_status SET problem = 'A_LATER_CODE', held_back = 'A_LATER_CODE'")
        fun source(value: String) = "UPDATE toadie_status SET source_address_sha256 = '$value'"
        statement.execute(source("0123456789abcdef".repeat(4)))
        statement.refused("toadie_status_source_address_sha256_check", source("a".repeat(63)))
        statement.refused("toadie_status_source_address_sha256_check", source("A".repeat(64)))
        statement.refused("toadie_status_source_address_sha256_check", source("g".repeat(64)))
        statement.refused("character varying(64)", source("a".repeat(65)))
    }

    private fun checkEntities(statement: Statement) {
        fun insert(id: Long, blueprint: String, identifier: String, gone: Long? = null) =
            "INSERT INTO toadie_entities (id, blueprint, identifier, title, gone_since) " +
                "VALUES ($id, '$blueprint', '$identifier', 'A title', ${gone ?: "NULL"})"
        statement.execute(insert(1, "Service", "Orders"))
        statement.execute(insert(2, "_team", "payments"))
        statement.execute(insert(4294967295, "b".repeat(100), "i".repeat(200)))
        // Names that are one here may be two in Toadie, and one that is gone keeps its names.
        statement.execute(insert(3, "service", "orders"))
        statement.execute(insert(4, "service", "orders", gone = 8))
        statement.execute(insert(5, "service", "Orders"))
        statement.refused("toadie_entities_pkey", insert(5, "service", "other"))
        statement.refused("toadie_entities_id_check", insert(0, "service", "zero"))
        statement.refused("toadie_entities_id_check", insert(4294967296, "service", "too-large"))
        statement.refused("toadie_entities_blueprint_check", insert(6, "", "x"))
        statement.refused("toadie_entities_identifier_check", insert(6, "service", ""))
        statement.refused("character varying(100)", insert(6, "b".repeat(101), "x"))
        statement.refused("character varying(200)", insert(6, "service", "i".repeat(201)))
    }

    private fun checkTeamsAndRelations(db: Connection, statement: Statement) {
        // A team that no `_team` entity has is kept: it is a name.
        statement.execute("INSERT INTO toadie_entity_teams (entity_id, team) VALUES (5, 'payments'), (5, 'nobody'), (4, 'payments')")
        statement.refused("toadie_entity_teams_pkey", "INSERT INTO toadie_entity_teams (entity_id, team) VALUES (5, 'payments')")
        statement.refused("toadie_entity_teams_team_check", "INSERT INTO toadie_entity_teams (entity_id, team) VALUES (5, '')")
        statement.refused("toadie_entity_teams_entity_id_fkey", "INSERT INTO toadie_entity_teams (entity_id, team) VALUES (99, 'x')")

        val insert = "INSERT INTO toadie_relations (from_id, relation, to_id) VALUES "
        statement.execute("$insert(5, 'uses', 2), (5, 'owns', 2), (2, 'uses', 5), (4, 'uses', 5)")
        statement.refused("toadie_relations_pkey", "$insert(5, 'uses', 2)")
        statement.refused("toadie_relations_relation_check", "$insert(5, '', 2)")
        statement.refused("toadie_relations_from_id_fkey", "$insert(99, 'uses', 2)")
        statement.refused("toadie_relations_to_id_fkey", "$insert(5, 'uses', 99)")

        // A pruned entity takes its teams and the relations at both of its ends.
        statement.execute("DELETE FROM toadie_entities WHERE id = 4")
        val teams = db.rows("SELECT entity_id, team FROM toadie_entity_teams ORDER BY team")
        assertEquals(listOf(listOf<String?>("5", "nobody"), listOf("5", "payments")), teams)
        assertEquals(listOf(listOf<String?>("3")), db.rows("SELECT count(*) FROM toadie_relations"))
    }

    private fun checkStaging(db: Connection, statement: Statement) {
        fun entity(reading: Int, id: Long, blueprint: String = "service", identifier: String = "orders", title: String = "Orders") =
            "INSERT INTO toadie_staged_entities (reading, id, blueprint, identifier, title, teams) " +
                "VALUES ($reading, $id, '$blueprint', '$identifier', '$title', '{payments,payments}')"
        statement.execute(entity(1, 1))
        statement.execute(entity(2, 1))
        statement.execute(entity(2, 2, "b".repeat(100), "i".repeat(200), "t".repeat(200)))
        statement.refused("toadie_staged_entities_pkey", entity(2, 1, identifier = "other"))
        statement.refused("toadie_staged_entities_id_check", entity(2, 0))
        statement.refused("toadie_staged_entities_id_check", entity(2, 4294967296))
        listOf("", "_user", "_User").forEach { statement.refused("toadie_staged_entities_blueprint_check", entity(2, 3, it)) }
        statement.refused("toadie_staged_entities_identifier_check", entity(2, 3, identifier = ""))
        statement.refused("character varying(100)", entity(2, 3, blueprint = "b".repeat(101)))
        statement.refused("character varying(200)", entity(2, 3, identifier = "i".repeat(201)))
        statement.refused("character varying(200)", entity(2, 3, title = "t".repeat(201)))
        assertEquals(listOf(listOf<String?>("{payments,payments}")), db.rows("SELECT DISTINCT teams::text FROM toadie_staged_entities"))

        fun relation(name: String = "uses", blueprint: String = "service", identifier: String = "not-yet-read") =
            "INSERT INTO toadie_staged_relations (reading, from_id, relation, target_blueprint, target_identifier) " +
                "VALUES (2, 1, '$name', '$blueprint', '$identifier')"
        // The target may not be in the staging tables yet: its page can come later.
        statement.execute(relation())
        statement.execute(relation("r".repeat(100), "_team", "i".repeat(200)))
        statement.refused("toadie_staged_relations_relation_check", relation(""))
        listOf("_user", "_USER").forEach {
            statement.refused("toadie_staged_relations_target_blueprint_check", relation(blueprint = it))
        }
        statement.refused("character varying(100)", relation(name = "r".repeat(101)))
        statement.refused("character varying(100)", relation(blueprint = "b".repeat(101)))
        statement.refused("character varying(200)", relation(identifier = "i".repeat(201)))
    }

    private fun checkReferences(db: Connection, statement: Statement) {
        // What V17 refused is refused still while no id is known.
        fun reference(identifier: String, toadieId: Long? = null, kind: String = "SAME") =
            "INSERT INTO asset_toadie_references (asset_id, kind, blueprint, identifier, toadie_id, created_by, created_at) " +
                "SELECT a.id, '$kind', 'service', '$identifier', ${toadieId ?: "NULL"}, u.id, 9 FROM assets a, users u LIMIT 1"
        statement.refused("uq_asset_toadie_references_names", reference("orders-db"))
        // No foreign key: an id the copy does not have is kept, and an entity that goes takes nothing from a reference.
        statement.execute("UPDATE asset_toadie_references SET toadie_id = 5 WHERE identifier = 'Orders-DB'")
        statement.execute("UPDATE asset_toadie_references SET toadie_id = 12345 WHERE identifier = 'checkout'")
        statement.execute("DELETE FROM toadie_entities")
        assertEquals(
            listOf(listOf<String?>("Orders-DB", "5"), listOf("checkout", "12345")),
            db.rows("SELECT identifier, toadie_id FROM asset_toadie_references ORDER BY id"),
        )
        // The same names with different ids, and without one: each is allowed. The same id twice is not, unless the kind differs.
        statement.execute(reference("orders-db", 6))
        statement.execute(reference("orders-db"))
        statement.refused("uq_asset_toadie_references_ids", reference("renamed", 6))
        statement.execute(reference("renamed", 6, "USED_BY"))
        statement.refused("uq_asset_toadie_references_names", reference("ORDERS-DB"))
        checkStates(statement, ::reference)
        assertEquals(
            listOf(listOf<String?>("idx_asset_toadie_references_asset"), listOf("idx_asset_toadie_references_last_names")),
            db.rows(
                "SELECT indexname FROM pg_indexes WHERE indexname IN " +
                    "('idx_asset_toadie_references_asset', 'idx_asset_toadie_references_last_names') ORDER BY indexname",
            ),
        )
        assertEquals(
            emptyList<List<String?>>(),
            db.rows("SELECT indexname FROM pg_indexes WHERE indexname = 'uq_asset_toadie_references_entity'"),
        )
    }
}
