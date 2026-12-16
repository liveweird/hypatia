package ch.nokillswit

import ch.nokillswit.catalog.importTimeAfter
import java.sql.Connection
import java.sql.DriverManager
import java.time.ZoneId
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.flywaydb.core.Flyway

private const val SIX_HOURS = 6 * 3_600_000L

/**
 * V13 on a database that already has schedules, in a schema of its own: a schedule goes on from its next import in UTC, and what has
 * none, a deleted database included, is left without a start and a zone. `MigrationChecksumTest` pins the file; this pins what it
 * does to data.
 */
class ImportTimesMigrationTest {
    private data class Times(
        val name: String,
        val everyHours: Int?,
        val next: Long?,
        val retry: Long?,
        val anchor: Long?,
        val zone: String?,
    )

    private fun Connection.times(): List<Times> = createStatement().use { statement ->
        statement.executeQuery(
            """SELECT name, import_every_hours, next_import_at, import_retry_at, import_anchor_at, import_time_zone
               FROM databases ORDER BY name""",
        ).use { rows ->
            generateSequence {
                if (!rows.next()) null
                else Times(
                    rows.getString(1), rows.getObject(2) as Int?, rows.getObject(3) as Long?, rows.getObject(4) as Long?,
                    rows.getObject(5) as Long?, rows.getString(6),
                )
            }.toList()
        }
    }

    @Test
    fun `V13 starts a schedule that exists at its next import in UTC and leaves the rest alone`() {
        val schema = "times_${UUID.randomUUID().toString().replace("-", "").take(10)}"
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
                migrateTo("12")
                val next = 1_900_000_000_123L
                db.createStatement().use { statement ->
                    statement.execute("SET search_path TO $schema")
                    // The seeded administrator owns all of them. The schedule has a retry pending, and a mail it wants.
                    statement.execute(
                        """INSERT INTO databases (name, engine, host, port, database_name, username, tls, created_by, created_at,
                                                  import_every_hours, import_mail, import_set_by, next_import_at, import_retry_at)
                           SELECT 'a scheduled', 'POSTGRESQL', 'db.example.test', 5432, 'x', 'u', 'DISABLED', id, 0, 6, TRUE, id, $next, 7
                           FROM users LIMIT 1""",
                    )
                    statement.execute(
                        """INSERT INTO databases (name, engine, host, port, database_name, username, tls, created_by, created_at)
                           SELECT 'b by hand', 'POSTGRESQL', 'db.example.test', 5432, 'x', 'u', 'DISABLED', id, 0 FROM users LIMIT 1""",
                    )
                    // What `DatabaseService.delete` leaves: the connection and the schedule are forgotten.
                    statement.execute(
                        """INSERT INTO databases (name, engine, created_by, created_at, marked_as_deleted)
                           SELECT 'c deleted', 'POSTGRESQL', id, 0, TRUE FROM users LIMIT 1""",
                    )
                }

                migrateTo("13")

                assertEquals(
                    listOf(
                        Times("a scheduled", 6, next, 7, anchor = next, zone = "UTC"),
                        Times("b by hand", null, null, null, anchor = null, zone = null),
                        Times("c deleted", null, null, null, anchor = null, zone = null),
                    ),
                    db.times(),
                )
                // The times that follow are the ones the schedule had: six hours on, whatever the date.
                assertEquals(next + SIX_HOURS, importTimeAfter(next, 6, ZoneId.of("UTC"), next))
                db.createStatement().use { statement ->
                    statement.execute("UPDATE databases SET import_time_zone = '${"z".repeat(64)}' WHERE name = 'a scheduled'")
                    assertFailsWith<java.sql.SQLException> {
                        statement.execute("UPDATE databases SET import_time_zone = '${"z".repeat(65)}' WHERE name = 'a scheduled'")
                    }
                }
            } finally {
                db.createStatement().use { it.execute("DROP SCHEMA $schema CASCADE") }
            }
        }
    }
}
