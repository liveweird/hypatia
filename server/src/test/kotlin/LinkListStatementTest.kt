package ch.nokillswit

import ch.nokillswit.catalog.LinkFilter
import ch.nokillswit.catalog.LinkListTooSlowException
import ch.nokillswit.catalog.LinkServiceKey
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.assets
import ch.nokillswit.catalog.pagedLinks
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.integration.readBounded
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * The statements of `list_links` as the database runs them (`.claude/docs/persistence.md` "The list of links"): the plan of a page in
 * the shape that once took over twenty seconds, and how long one may run.
 *
 * That shape is a database with a few links, the newest ones, beside one with many links over few tables. PostgreSQL then expects to
 * meet a page of them soon if it walks the primary key, and compares every link on the way with the whole array of tables. As
 * `LineageCheckTest` does, the catalog is inserted, analyzed and ROLLED BACK in one transaction.
 */
class LinkListStatementTest {

    private fun databaseId(name: String) = "(SELECT id FROM databases WHERE name = '$name')"

    /** A database of one schema and [tables] tables, with [links] links from a table to the next. */
    private fun database(name: String, tables: Int, links: Int): List<String> {
        val id = databaseId(name)
        val numbered = "(SELECT id, row_number() OVER (ORDER BY id) - 1 AS n FROM assets " +
            "WHERE kind = 'TABLE' AND database_id = $id)"
        return listOf(
            "INSERT INTO databases (name, engine, schemas, created_by, created_at) " +
                "SELECT '$name', 'POSTGRESQL', '[]', min(id), 0 FROM users",
            "INSERT INTO assets (kind, database_id, name, state_changed_at, created_at) " +
                "SELECT 'DATABASE', id, name, 0, 0 FROM databases WHERE id = $id",
            "INSERT INTO assets (kind, database_id, parent_id, name, state_changed_at, created_at) " +
                "SELECT 'SCHEMA', database_id, id, 'public', 0, 0 FROM assets WHERE kind = 'DATABASE' AND database_id = $id",
            "INSERT INTO assets (kind, database_id, parent_id, schema_id, name, state_changed_at, created_at, table_type) " +
                "SELECT 'TABLE', s.database_id, s.id, s.id, 't' || g, 0, 0, 'BASE_TABLE' " +
                "FROM assets s, generate_series(1, $tables) g WHERE s.kind = 'SCHEMA' AND s.database_id = $id",
            "INSERT INTO asset_links (kind, source_id, target_id, source_table_id, target_table_id, provenance, constraint_name, " +
                "created_at) SELECT 'DERIVED_FROM', s.id, r.id, s.id, r.id, 'DATABASE', 'plan' || g, 0 " +
                "FROM generate_series(1, $links) g JOIN $numbered s ON s.n = g % $tables " +
                "JOIN $numbered r ON r.n = (g + 1) % $tables ORDER BY g",
        )
    }

    @Test
    fun `a page of links is found by the tables of its place and never by walking the links in id order`() = testApplication {
        usePostgresTestcontainer()
        startApplication()
        val database = sharedDatabaseForTests()
        val catalog = database("link-plan-large", tables = 100, links = 10_000) +
            database("link-plan-small", tables = 200, links = 20) + listOf("ANALYZE assets", "ANALYZE asset_links")
        val small = databaseId("link-plan-small")
        val plans = suspendTransaction(database) {
            catalog.forEach { exec(it) }
            exec("SET LOCAL enable_seqscan = off")
            val places = SqlText("SELECT id FROM assets WHERE database_id = $small AND kind IN ('DATABASE', 'SCHEMA')")
                .rows { it.id("id") }
            val databaseId = SqlText("SELECT id FROM databases WHERE id = $small").rows { it.id("id") }.single()
            val reaches = listOf(Reach.EVERYTHING, Reach.of(seesAll = false, changesAll = true, mapOf(databaseId to false)))
            val explained = assets(places).flatMap { within ->
                reaches.map { reach ->
                    val statement = pagedLinks(LinkFilter(within), PageRequest(1, 20, emptyList()), reach)
                    SqlText("EXPLAIN ").add(statement).rows { it.get(0, String::class.java).orEmpty() }.joinToString("\n")
                }
            }
            rollback()
            explained
        }
        // relpages and reltuples are not transactional: what the rolled-back ANALYZE left is corrected for the next test.
        suspendTransaction(database) {
            exec("ANALYZE assets")
            exec("ANALYZE asset_links")
        }
        for (plan in plans) {
            assertFalse("asset_links_pkey" in plan, plan)
            assertContains(plan, "idx_asset_links_source_table")
            assertContains(plan, "idx_asset_links_target_table")
        }
    }

    /** A held lock stands for a statement that has much to do. */
    @Test
    fun `a list that takes too long is stopped in the database too, under the deadline of its tool`() = testApplication {
        usePostgresTestcontainer()
        startApplication()
        val admin = catalogAdmin()
        val database = admin.addDatabase(freshName("slow"))
        admin.importSchemas(database.id, shopSchema())
        val filter = LinkFilter(admin.assetsByPath(database.id).getValue("${database.name}.public"))
        val links = application.attributes[LinkServiceKey]
        val page = PageRequest(1, 20, emptyList())
        suspend fun list() = links.list(filter, page, Reach.EVERYTHING)

        val holder = holdLocks("LOCK TABLE asset_links IN ACCESS EXCLUSIVE MODE")
        try {
            // As `list_links` calls it: whichever of the two deadlines is first, the answer comes then and nothing works on behind it.
            val asked = TimeSource.Monotonic.markNow()
            withContext(Dispatchers.IO) { assertFails { readBounded { list() } } }
            assertTrue(asked.elapsedNow() < ANSWERED_WITHIN, "the statement's own time is 5 s, the answer took ${asked.elapsedNow()}")
            assertNobodyWaitsFor(holder.pid)
            // Without the tool's deadline, the statement's own is told as what it is.
            assertFailsWith<LinkListTooSlowException> { list() }
        } finally {
            holder.release()
        }
        assertEquals(2, list().page.total)
    }

    /** The statement's time starts a moment after the tool's, so it may end a moment after the answer: not the 30 s of any other. */
    private suspend fun assertNobodyWaitsFor(holderPid: Int) {
        suspend fun waiting() = suspendTransaction(sharedDatabaseForTests()) {
            SqlText("SELECT count(*) FROM pg_stat_activity WHERE $holderPid = ANY(pg_blocking_pids(pid))").long()
        }
        withContext(Dispatchers.IO) { withTimeoutOrNull(STOPPED_WITHIN_MILLIS) { while (waiting() > 0) delay(25) } }
        assertEquals(0, waiting(), "a backend goes on working after the answer")
    }

    private companion object {
        const val STOPPED_WITHIN_MILLIS = 3_000L

        /** Well under the 30 s any statement has, and room for a loaded machine. */
        val ANSWERED_WITHIN = 20.seconds
    }
}
