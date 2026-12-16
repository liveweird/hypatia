package ch.nokillswit

import ch.nokillswit.catalog.AssetState
import ch.nokillswit.connectors.ReferenceSnapshot
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableName
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.sync.SyncAction
import ch.nokillswit.sync.SyncPlan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Which stored asset an imported one continues (`sync/SyncMatch.kt`). A wrong answer puts a description or "personal data" on the wrong
 * column without anybody noticing, so each test follows the ids through an import.
 */
class SyncMatchTest {
    private fun table(name: String, id: String?, vararg columns: Pair<String, String?>) = TableSnapshot(
        name,
        columns = columns.map { (column, columnId) -> columnOf(column, "text").also { it.externalId = columnId } },
    ).also { it.externalId = id }

    private fun schema(name: String, vararg tables: TableSnapshot, id: String? = null) =
        SchemaSnapshot(name, tables = tables.toList()).also { it.externalId = id }

    private fun SyncPlan.actions() = changes.map { it.action to it.path }

    // --- columns ------------------------------------------------------------------------------------------------------------

    @Test
    fun `a column renamed while a new one takes its name keeps its identity`() {
        val catalog = FakeCatalog()
        catalog.import(schema("app", table("person", "7", "id" to "1", "email" to "2")))
        val email = catalog.id("app.person.email")

        val plan = catalog.import(schema("app", table("person", "7", "id" to "1", "email_old" to "2", "email" to "3")))

        assertEquals(email, catalog.id("app.person.email_old"), "what is known of the old addresses stays with them")
        assertNotEquals(email, catalog.id("app.person.email"))
        val expected = listOf(SyncAction.RENAMED to "shop.app.person.email_old", SyncAction.ADDED to "shop.app.person.email")
        assertEquals(expected, plan.actions())
    }

    @Test
    fun `columns that pass their names on or trade them keep their identities`() {
        val catalog = FakeCatalog()
        catalog.import(schema("app", table("t", "7", "a" to "1", "b" to "2")))
        val first = catalog.id("app.t.a")
        val second = catalog.id("app.t.b")

        catalog.import(schema("app", table("t", "7", "b" to "1", "c" to "2")))
        assertEquals(listOf(first, second), listOf(catalog.id("app.t.b"), catalog.id("app.t.c")), "a, b became b, c")

        catalog.import(schema("app", table("t", "7", "c" to "1", "b" to "2")))
        assertEquals(listOf(first, second), listOf(catalog.id("app.t.c"), catalog.id("app.t.b")), "b and c traded names")
    }

    @Test
    fun `a column made to replace another takes over what was known of it`() {
        val catalog = FakeCatalog()
        catalog.import(schema("app", table("t", "7", "id" to "1", "x" to "2")))
        val id = catalog.id("app.t.id")
        catalog.import(schema("app", table("t", "7", "id" to "1", "x" to "2", "id_new" to "3")))

        val plan = catalog.import(schema("app", table("t", "7", "x" to "2", "id" to "3")))

        assertEquals(id, catalog.id("app.t.id"))
        assertEquals(listOf(SyncAction.REMOVED to "shop.app.t.id_new"), plan.actions())
        assertEquals("3", catalog.find("app.t.id")?.structure?.externalId, "the next rename is recognized by the new number")
    }

    @Test
    fun `a column's number means nothing in a table made anew`() {
        val catalog = FakeCatalog()
        catalog.import(schema("app", table("t", "7", "a" to "1", "b" to "2")))
        val ids = listOf("app.t.a", "app.t.b").map(catalog::id)

        val plan = catalog.import(schema("app", table("t", "8", "b" to "1", "a" to "2")))

        assertEquals(ids, listOf("app.t.a", "app.t.b").map(catalog::id), "names decide after a drop and create")
        assertEquals(emptyList(), plan.actions())
    }

    // --- tables -------------------------------------------------------------------------------------------------------------

    @Test
    fun `a table that takes another's place by name takes over its documentation`() {
        val catalog = FakeCatalog()
        catalog.import(schema("app", table("orders", "1", "id" to "1")))
        val orders = catalog.id("app.orders")

        catalog.import(schema("app", table("orders", "2", "id" to "1"), table("orders_old", "1", "id" to "1")))

        assertEquals(orders, catalog.id("app.orders"), "people document the orders table, not the number behind it")
        assertNotEquals(orders, catalog.id("app.orders_old"))
    }

    @Test
    fun `a table moved to another schema keeps its identity and its columns`() {
        val catalog = FakeCatalog()
        catalog.import(schema("app", table("orders", "1", "id" to "1", "total" to "2")), schema("sales"))
        val ids = listOf("app.orders", "app.orders.total").map(catalog::id)

        val plan = catalog.import(schema("app"), schema("sales", table("orders", "1", "id" to "1", "total" to "2")))

        assertEquals(ids, listOf("sales.orders", "sales.orders.total").map(catalog::id))
        assertNull(catalog.find("app.orders", AssetState.REMOVED), "it moved, so nothing was removed")
        assertEquals(listOf(SyncAction.RENAMED to "shop.sales.orders"), plan.actions())
        assertEquals(mapOf("name.from" to "app.orders", "name.to" to "sales.orders"), plan.events.single().params)
        assertEquals(3, plan.updated.size, "the columns carry their schema too")
    }

    @Test
    fun `a table can move into a schema that is new, and out of one that is gone`() {
        val catalog = FakeCatalog()
        catalog.import(schema("app", table("orders", "1", "id" to "1")))
        val orders = catalog.id("app.orders")

        val plan = catalog.import(schema("sales", table("orders", "1", "id" to "1"), table("items", "2", "id" to "1")))

        assertEquals(orders, catalog.id("sales.orders"))
        assertEquals(
            listOf(
                SyncAction.REMOVED to "shop.app",
                SyncAction.ADDED to "shop.sales",
                SyncAction.RENAMED to "shop.sales.orders",
            ),
            plan.actions(),
        )
        assertEquals(1, plan.summary.added.tables, "the moved one is not counted as added")
        assertEquals(0, plan.summary.removed.tables)
        assertEquals(mapOf("tables" to "1", "columns" to "1"), plan.changes.single { it.action == SyncAction.ADDED }.details)
    }

    @Test
    fun `a table that moved and was renamed leaves its old name to a new one`() {
        val catalog = FakeCatalog()
        catalog.import(schema("app"), schema("sales", table("orders", "1", "id" to "1")))
        val orders = catalog.id("sales.orders")

        catalog.import(schema("app", table("orders_2025", "1", "id" to "1")), schema("sales", table("orders", "2", "key" to "1")))

        assertEquals(orders, catalog.id("sales.orders"), "a table of that name in its own schema comes first")
        assertNotEquals(orders, catalog.id("app.orders_2025"))

        val other = FakeCatalog()
        other.import(schema("sales", table("orders", "1", "id" to "1")), schema("app", table("orders", "9", "id" to "1")))
        val moved = other.id("sales.orders")
        val plan = other.import(schema("sales"), schema("app", table("orders", "9", "id" to "1"), table("orders_2025", "1", "id" to "1")))
        assertEquals(moved, other.id("app.orders_2025"))
        assertEquals("sales.orders", plan.events.single().params["name.from"])
        assertEquals("app.orders_2025", plan.events.single().params["name.to"])
    }

    @Test
    fun `a table does not move out of a schema that a partial import leaves out`() {
        val catalog = FakeCatalog()
        catalog.import(schema("app", table("orders", "1", "id" to "1")), schema("sales"))
        val orders = catalog.id("app.orders")

        catalog.import(schema("sales", table("orders", "1", "id" to "1")), complete = false)

        assertEquals(orders, catalog.id("app.orders"))
        assertNotEquals(orders, catalog.id("sales.orders"))
    }

    @Test
    fun `a document does not make the catalog forget what a connection knows`() {
        val catalog = FakeCatalog()
        catalog.import(schema("app", table("orders", "1", "id" to "1", "total" to "2"), id = "5"))
        val total = catalog.id("app.orders.total")

        assertEquals(emptyList(), catalog.import(schema("app", table("orders", null, "id" to null, "total" to null))).actions())
        catalog.import(schema("core", table("purchases", "1", "id" to "1", "amount" to "2"), id = "5"))

        assertEquals(total, catalog.id("core.purchases.amount"), "the schema, the table and the column were all renamed at once")
    }

    // --- links in the history -----------------------------------------------------------------------------------------------

    @Test
    fun `a foreign key or a view's source that comes or goes is a change of its table`() {
        val catalog = FakeCatalog()
        val person = table("person", "1", "id" to "1")
        val orders = table("orders", "2", "person_id" to "1")
        val view = table("totals", "3", "n" to "1")
        catalog.import(schema("app", person, orders, view))
        val named = orders.copy(references = listOf(fkOf("orders_person_fk", "person_id", "person")))
        val reading = view.copy(derivedFrom = listOf(TableName(null, "orders")))

        val added = catalog.import(schema("app", person, named, reading))
        assertEquals(
            mapOf(
                "shop.app.orders" to mapOf("changed" to "references", "references.added" to "orders_person_fk"),
                "shop.app.totals" to mapOf("changed" to "derivedFrom", "derivedFrom.added" to "app.orders"),
            ),
            added.changes.associate { it.path to it.details },
        )
        assertEquals(setOf(catalog.id("app.orders"), catalog.id("app.totals")), added.events.map { it.assetId }.toSet())
        assertEquals(2, added.summary.changed.tables)

        val unnamed = orders.copy(references = listOf(ReferenceSnapshot(null, listOf("person_id"), null, "person", listOf("id"))))
        val swapped = catalog.import(schema("app", person, unnamed, reading))
        val details = assertNotNull(swapped.changes.singleOrNull()).details
        assertEquals("person_id → app.person.id", details["references.added"], "a key without a name is told by what it joins")
        assertEquals("orders_person_fk", details["references.removed"])
        assertTrue(catalog.import(schema("app", person, unnamed, reading)).changes.isEmpty())
    }

    @Test
    fun `a column of a key that leads outside the import is a key column without a link`() {
        val catalog = FakeCatalog()
        val orders = table("orders", "2", "person_id" to "1", "note" to "2").also { it.columnsReferringOutside = setOf("person_id") }

        catalog.import(schema("app", orders))

        assertEquals(true, catalog.find("app.orders.person_id")?.structure?.inForeignKey)
        assertEquals(false, catalog.find("app.orders.note")?.structure?.inForeignKey)
        assertEquals(0, catalog.linkCount())
    }
}
