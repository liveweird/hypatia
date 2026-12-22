package ch.nokillswit

import ch.nokillswit.catalog.AssetEventType
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.decodeParams
import ch.nokillswit.infra.db.text
import ch.nokillswit.sync.SyncAction
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * An import writes its rows a statement at a time (`SyncWrites.kt`, `MultiRowInsert.kt`) and makes the params of a history entry as it
 * writes it, not when it plans. What is written is what the plan says, which the planner's own tests pin: the same events, the same
 * params, the same order, whatever the number of statements it takes.
 */
class SyncHistoryChunksTest {
    private data class Entry(val asset: String, val type: AssetEventType, val params: Map<String, String>)

    private fun table(number: Int, generation: Int) = TableSnapshot(
        name = "t$number",
        comment = "Table $number",
        columns = List(COLUMNS) { column ->
            columnOf(
                name = "t${number}_c$column",
                // Every seventh column changes its type as well as its comment.
                dataType = if (generation > 0 && (number + column) % 7 == 0) "bigint" else "integer",
                comment = "Column $column of table $number, as of generation $generation",
            )
        },
    )

    private fun schema(generation: Int, tables: IntRange) = SchemaSnapshot("s", "A schema", tables.map { table(it, generation) })

    @Test
    fun `a history of thousands of events is the one the plan says, in its order, however many statements it takes`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.addDatabase()
        // More than one statement of rows (500 assets) and of events (1,600): the comment of 2,340 columns changes, that of some 330
        // of them their type as well, and ten tables are gone.
        admin.importSchemas(db.id, schema(0, 0 until TABLES), complete = true)
        val catalog = FakeCatalog()
        catalog.import(schema(0, 0 until TABLES))
        val second = schema(1, 0 until TABLES - GONE)
        val expected = catalog.plan(listOf(second)).events.map { event ->
            Entry(catalog.assets.single { it.id == event.assetId }.name, event.action.eventType(), event.params)
        }
        assertTrue(expected.size > 1_600, "more events than one statement holds: ${expected.size}")
        assertTrue(expected.any { it.type == AssetEventType.REMOVED }, "removals are part of it")

        admin.importSchemas(db.id, second, complete = true)

        val written = suspendTransaction(sharedDatabaseForTests()) {
            SqlText(
                """SELECT a.name, e.event_type, e.params FROM asset_events e JOIN assets a ON a.id = e.asset_id
                    WHERE a.database_id = """,
            ).bind(db.id).sql(" ORDER BY e.id").rows {
                Entry(it.text("name"), AssetEventType.valueOf(it.text("event_type")), decodeParams(it.text("params")))
            }
        }
        assertEquals(expected.size, written.size)
        assertEquals(expected, written)
    }

    private fun SyncAction.eventType() = when (this) {
        SyncAction.REMOVED -> AssetEventType.REMOVED
        SyncAction.RESTORED -> AssetEventType.RESTORED
        SyncAction.RENAMED -> AssetEventType.RENAMED
        SyncAction.CHANGED -> AssetEventType.STRUCTURE_CHANGED
        SyncAction.ADDED -> error("A new asset has no history")
    }

    private companion object {
        const val TABLES = 400
        const val COLUMNS = 6
        const val GONE = 10
    }
}
