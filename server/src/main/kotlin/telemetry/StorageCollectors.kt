package ch.nokillswit.telemetry

import ch.nokillswit.infra.catchingFailures
import ch.nokillswit.plugins.safeForLog
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("ch.nokillswit.telemetry.StorageCollectors")

/**
 * The storage groups the catalog section reports, HAND-LISTED: every table of the `public` schema except Flyway's own history
 * belongs to exactly one group (`StorageCollectorsTest` fails when a migration adds a table that is in none, or lists one twice),
 * so a group's size is the sum of its tables' `pg_total_relation_size` (heap, TOAST and indexes). The group names are only map
 * lookups and labels; no SQL text is built from them.
 */
internal val STORAGE_GROUPS: Map<String, List<String>> = linkedMapOf(
    "structure" to listOf("databases", "assets", "table_keys", "asset_links"),
    "metadata" to listOf(
        "classifications", "asset_classifications", "owners", "asset_toadie_references", "lineage_exemptions", "suggestions",
        "asset_owner_keeps",
        "saved_queries", "saved_filters", "graph_positions", "toadie_connection", "toadie_status", "toadie_entities", "toadie_entity_teams",
        "toadie_relations", "toadie_staged_entities", "toadie_staged_relations",
    ),
    "history" to listOf("asset_events", "sync_runs"),
    "accounts" to listOf(
        "users", "user_disabled_features", "auth_sessions", "revoked_tokens", "password_reset_tokens", "integration_clients",
        "integration_client_databases", "mail_settings", "sso_settings", "app_switches",
    ),
    "telemetry" to listOf("telemetry_processes", "telemetry_samples"),
)

/** The table Flyway keeps its own history in: in no storage group (it is not catalog data and has no business entity). */
internal const val FLYWAY_TABLE = "flyway_schema_history"

/**
 * One counted kind of row: its [label] is the figure's `label` (and the name the panel translates), [table] the table it is
 * counted in and [where] the fixed predicate that keeps what a user sees (null: every row). Both are constants of this file,
 * never input, so the SQL below splices them safely.
 */
internal class CountedRows(val label: String, val table: String, val where: String? = null)

/** What the catalog is made of, counted: the structure, what was said about it, and the history. */
internal val COUNTED_ROWS: List<CountedRows> = listOf(
    CountedRows("databases", "databases", "NOT marked_as_deleted"),
    CountedRows("tables", "assets", "kind = 'TABLE' AND state = 'ACTIVE'"),
    CountedRows("columns", "assets", "kind = 'COLUMN' AND state = 'ACTIVE'"),
    CountedRows("links", "asset_links", "active"),
    CountedRows("classifications", "classifications", "NOT marked_as_deleted"),
    CountedRows("owners", "owners", "NOT marked_as_deleted"),
    CountedRows("suggestions_pending", "suggestions", "status = 'PENDING'"),
    CountedRows("asset_events", "asset_events"),
    CountedRows("sync_runs", "sync_runs"),
)

/** A belt-and-braces check on the one thing interpolated into SQL: a [COUNTED_ROWS] table name, never input. */
private val IDENTIFIER = Regex("[a-z][a-z0-9_]*")

private fun sqlIdentifier(name: String): String {
    require(IDENTIFIER.matches(name)) { "not a plain table name: $name" }
    return name
}

/**
 * The catalog section's readings: `db.size` (`pg_database_size`), `db.group.size` per [STORAGE_GROUPS] entry and `catalog.rows` per
 * [COUNTED_ROWS] entry. The only text interpolated into SQL is the fixed [COUNTED_ROWS] table and predicate, the table guarded by
 * [sqlIdentifier]'s plain-name check - never input. Catalog sizes plus `count(*)` only: no table's content is ever selected, so the
 * figures are structure about the catalog and never a row of a catalogued database (and not even a description). Every statement runs
 * in a transaction of its own (see [HeavyReader]). A count that fails (or is cancelled by a statement timeout) is a MISSING row for that
 * kind, logged once with the failure class only: it never costs the database size, the group sizes or the other counts.
 */
internal suspend fun HeavyReader.storageReadings(counted: List<CountedRows> = COUNTED_ROWS): List<Reading> {
    val total = read { query("SELECT pg_database_size(current_database())") { it.get(0, Long::class.javaObjectType) ?: 0L }.single() }
    val sizes = read {
        query(
            """
            SELECT c.relname, pg_total_relation_size(c.oid)::bigint
            FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
            WHERE n.nspname = 'public' AND c.relkind IN ('r', 'm')
            """.trimIndent(),
        ) { it.get(0, String::class.java).orEmpty() to (it.get(1, Long::class.javaObjectType) ?: 0L) }.toMap()
    }
    val groups = STORAGE_GROUPS.map { (group, tables) ->
        Reading(TelemetryMetrics.DB_GROUP_SIZE, tables.sumOf { sizes[it] ?: 0L }.toDouble(), group)
    }
    val rows = counted.mapNotNull { kind ->
        val where = kind.where?.let { " WHERE $it" }.orEmpty()
        catchingFailures(
            block = {
                val count = read {
                    val sql = "SELECT count(*)::bigint FROM ${sqlIdentifier(kind.table)}$where"
                    query(sql) { it.get(0, Long::class.javaObjectType) ?: 0L }.single()
                }
                Reading(TelemetryMetrics.CATALOG_ROWS, count.toDouble(), kind.label)
            },
            onFailure = { e ->
                log.warn("Catalog count {} failed, its row is left out", kind.label, e.safeForLog())
                null
            },
        )
    }
    return listOf(Reading(TelemetryMetrics.DB_SIZE, total.toDouble())) + groups + rows
}
