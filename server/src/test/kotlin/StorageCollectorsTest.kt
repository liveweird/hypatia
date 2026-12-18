package ch.nokillswit

import ch.nokillswit.telemetry.COUNTED_ROWS
import ch.nokillswit.telemetry.CountedRows
import ch.nokillswit.telemetry.FLYWAY_TABLE
import ch.nokillswit.telemetry.HeavyReader
import ch.nokillswit.telemetry.MetricDef
import ch.nokillswit.telemetry.Reading
import ch.nokillswit.telemetry.STORAGE_GROUPS
import ch.nokillswit.telemetry.TelemetryMetrics
import ch.nokillswit.telemetry.query
import ch.nokillswit.telemetry.storageReadings
import io.ktor.client.request.delete
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `telemetry/StorageCollectors.kt` over the shared container: the hand-listed groups cover every `public` table exactly once (a
 * migration that adds a table fails here until it is assigned), the sizes are the catalog's, and `catalog.rows` equals an independent
 * `count(*)` of the same rows - read by SQL of the test's own, not through the collector.
 */
class StorageCollectorsTest {
    private val reader = HeavyReader(telemetryStore())

    private suspend fun publicTables(): List<String> = suspendTransaction(sharedDatabaseForTests()) {
        query("SELECT tablename FROM pg_tables WHERE schemaname = 'public'") { it.get(0, String::class.java).orEmpty() }
    }.filterNot { it == FLYWAY_TABLE }

    private suspend fun independentCount(table: String, where: String?): Long = suspendTransaction(sharedDatabaseForTests()) {
        val clause = where?.let { " WHERE $it" }.orEmpty()
        query("SELECT count(*)::bigint FROM $table$clause") { it.get(0, Long::class.javaObjectType) ?: 0L }.single()
    }

    private suspend fun rows(): Map<String, Long> =
        reader.storageReadings().filter { it.metric == TelemetryMetrics.CATALOG_ROWS }.associate { it.label to it.value.toLong() }

    private fun List<Reading>.of(metric: MetricDef) = filter { it.metric == metric }

    @Test
    fun `every public table is in exactly one storage group`() = runBlocking {
        val tables = publicTables()
        val grouped = STORAGE_GROUPS.values.flatten()
        assertEquals(emptyList(), tables - grouped.toSet(), "a table is in no group: assign it in StorageCollectors.kt")
        assertEquals(emptyList(), grouped.groupingBy { it }.eachCount().filterValues { it > 1 }.keys.toList(), "a table is in two groups")
        assertEquals(emptyList(), grouped - tables.toSet(), "a group names a table that does not exist")
        assertTrue(FLYWAY_TABLE !in grouped)
    }

    @Test
    fun `every counted kind sits in a grouped table, and only plain names are ever interpolated`() {
        val grouped = STORAGE_GROUPS.values.flatten().toSet()
        assertEquals(emptyList(), COUNTED_ROWS.map { it.table }.filterNot { it in grouped }, "a counted table is in no storage group")
        assertEquals(COUNTED_ROWS.size, COUNTED_ROWS.map { it.label }.toSet().size, "a kind is counted twice")
        assertTrue(COUNTED_ROWS.all { Regex("[a-z][a-z0-9_]*").matches(it.table) })
    }

    @Test
    fun `the readings carry the database size and one size per group`() = runBlocking {
        val readings = reader.storageReadings()
        val database = readings.of(TelemetryMetrics.DB_SIZE).single()
        assertEquals("", database.label)
        val groups = readings.of(TelemetryMetrics.DB_GROUP_SIZE)
        assertEquals(STORAGE_GROUPS.keys.toList(), groups.map { it.label })
        assertTrue(groups.all { it.value > 0.0 }, "every group holds relations with at least an index page: $groups")
        assertTrue(groups.sumOf { it.value } <= database.value, "the groups are part of the database")
    }

    @Test
    fun `row counts equal an independent count of the same rows`() = runBlocking {
        val counted = rows()
        assertEquals(COUNTED_ROWS.map { it.label }.toSet(), counted.keys)
        for (kind in COUNTED_ROWS) {
            assertEquals(independentCount(kind.table, kind.where), counted.getValue(kind.label), kind.label)
        }
    }

    @Test
    fun `one failing count is a missing row, and the sizes and the other counts are still written`() = runBlocking {
        val broken = CountedRows("broken", "no_such_table")
        val readings = reader.storageReadings(listOf(COUNTED_ROWS.first(), broken, COUNTED_ROWS.last()))
        val kept = listOf(COUNTED_ROWS.first().label, COUNTED_ROWS.last().label)
        assertEquals(kept, readings.of(TelemetryMetrics.CATALOG_ROWS).map { it.label })
        assertEquals(1, readings.of(TelemetryMetrics.DB_SIZE).size)
        assertEquals(STORAGE_GROUPS.keys.toList(), readings.of(TelemetryMetrics.DB_GROUP_SIZE).map { it.label })
    }

    @Test
    fun `links count only the active ones`() = runBlocking {
        val links = COUNTED_ROWS.single { it.label == "links" }
        assertEquals("active", links.where)
        assertTrue(independentCount("asset_links", where = null) >= rows().getValue("links"))
    }

    @Test
    fun `a database that leaves the catalog stops counting, and its history stays counted`() = testApplication {
        usePostgresTestcontainer()
        val client = catalogAdmin()
        val before = rows()
        val database = client.shopDatabase()
        val during = rows()
        assertEquals(before.getValue("databases") + 1, during.getValue("databases"))
        assertEquals(before.getValue("tables") + 3, during.getValue("tables"), "two tables and a view")
        assertEquals(before.getValue("columns") + 8, during.getValue("columns"))
        assertTrue(during.getValue("links") > before.getValue("links"), "the foreign key and the view's lineage")
        assertEquals(before.getValue("sync_runs") + 1, during.getValue("sync_runs"))

        assertEquals(HttpStatusCode.NoContent, client.delete("/api/v1/databases/${database.id}").status)
        val after = rows()
        assertEquals(before.getValue("databases"), after.getValue("databases"))
        assertEquals(before.getValue("tables"), after.getValue("tables"), "its assets are DELETED, not ACTIVE")
        assertEquals(before.getValue("columns"), after.getValue("columns"))
        assertEquals(before.getValue("links"), after.getValue("links"), "the links of a database that leaves are deleted")
        assertEquals(during.getValue("asset_events"), after.getValue("asset_events"), "the history of an asset is never removed with it")
        assertEquals(during.getValue("sync_runs"), after.getValue("sync_runs"), "the runs survive a soft-deleted database")
        assertTrue(independentCount("databases", where = null) > after.getValue("databases"), "the soft-deleted row is still stored")
    }
}
