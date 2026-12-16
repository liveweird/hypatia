package ch.nokillswit

import ch.nokillswit.catalog.AssetCounts
import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.KeyKind
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.LinkTransformation.AGGREGATED
import ch.nokillswit.catalog.LinkTransformation.COPY
import ch.nokillswit.catalog.TableType
import ch.nokillswit.connectors.ColumnSource
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.ConnectorException
import ch.nokillswit.connectors.KeySnapshot
import ch.nokillswit.connectors.ReferenceSnapshot
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableName
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.connectors.TypeFacts
import ch.nokillswit.sync.Node
import ch.nokillswit.sync.Structure
import ch.nokillswit.sync.SyncAction
import ch.nokillswit.sync.SyncChange
import ch.nokillswit.sync.SyncPlan
import ch.nokillswit.sync.SyncSummary
import ch.nokillswit.sync.chunks
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `planSync` (`sync/SyncPlan.kt`) is pure: it compares an import with the stored catalog and says what to write. [FakeCatalog] plays
 * the writer in memory, so a test imports a sequence of documents the way a database would see them.
 */
class SyncPlanTest {
    private fun path(vararg names: String) = ch.nokillswit.catalog.AssetPath.format(listOf("shop") + names)

    private fun SyncPlan.change(action: SyncAction, path: String): SyncChange =
        assertNotNull(changes.singleOrNull { it.action == action && it.path == path }, "no $action change at $path in $changes")

    private fun shop(vararg tables: TableSnapshot, schema: String = "public") = SchemaSnapshot(schema, tables = tables.toList())

    private fun assertNothingToDo(plan: SyncPlan) {
        assertEquals(SyncSummary(), plan.summary)
        assertEquals(emptyList(), plan.changes)
        assertEquals(0, plan.changesTotal)
        assertEquals(emptyList(), plan.events)
        assertTrue(plan.removed.isEmpty() && plan.renamed.isEmpty() && plan.updated.isEmpty() && plan.inserted.isEmpty())
        assertTrue(plan.rekeyed.isEmpty() && plan.linksAdded.isEmpty() && plan.linksRemoved.isEmpty())
    }

    // --- first import and the unchanged case -------------------------------------------------------------------------------

    @Test
    fun `a first import adds everything under one line per schema and plans no history`() {
        val plan = FakeCatalog().plan(listOf(shopSchema()))

        assertEquals(12, plan.inserted.size, "one schema, three tables, eight columns")
        assertEquals(AssetCounts(schemas = 1, tables = 3, columns = 8), plan.summary.added)
        assertEquals(
            listOf(SyncChange(SyncAction.ADDED, AssetKind.SCHEMA, path("public"), mapOf("tables" to "3", "columns" to "8"))),
            plan.changes,
        )
        assertEquals(1, plan.changesTotal)
        assertEquals(emptyList(), plan.events, "a new asset has no history yet")
        assertEquals(setOf("customers", "orders"), plan.rekeyed.map { it.name }.toSet(), "only tables with keys are written")
        assertEquals(2, plan.summary.linksAdded)
        assertEquals(setOf(LinkKind.REFERENCES, LinkKind.DERIVED_FROM), plan.linksAdded.map { it.kind }.toSet())
        assertEquals(0, plan.summary.linksRemoved)
    }

    @Test
    fun `an unchanged database plans nothing`() {
        val catalog = FakeCatalog()
        catalog.import(shopSchema())
        assertNothingToDo(catalog.plan(listOf(shopSchema())))
        assertEquals(2, catalog.linkCount())
    }

    @Test
    fun `a column's derived facts and key roles are part of its structure`() {
        val table = TableSnapshot(
            "t",
            columns = listOf(
                columnOf("id", "bigint", nullable = false),
                columnOf("code", "character varying(20)", comment = "  ", defaultExpression = " "),
                columnOf("ref", "integer"),
                columnOf("n", "numeric(8,3)"),
            ),
            keys = listOf(
                pkOf("t", "id"),
                KeySnapshot(KeyKind.UNIQUE, "t_code_key", listOf("code")),
                KeySnapshot(KeyKind.INDEX, "t_ref_idx", listOf("ref")),
                KeySnapshot(KeyKind.CHECK, "t_check", listOf("n"), "n > 0"),
            ),
            references = listOf(fkOf("t_ref_fk", "ref", "t")),
        )
        val columns = FakeCatalog().plan(listOf(shop(table))).inserted.filter { it.kind == AssetKind.COLUMN }.associateBy { it.name }

        assertTrue(columns.getValue("id").structure.inPrimaryKey)
        assertTrue(columns.getValue("id").structure.inIndex, "a primary key is an index")
        assertEquals(8L, columns.getValue("id").structure.byteLength)
        assertTrue(columns.getValue("code").structure.inUnique)
        assertEquals(20, columns.getValue("code").structure.charLength)
        assertNull(columns.getValue("code").structure.comment, "a blank comment is no comment")
        assertNull(columns.getValue("code").structure.defaultExpression)
        assertTrue(columns.getValue("ref").structure.inForeignKey)
        assertTrue(columns.getValue("ref").structure.inIndex)
        assertTrue(!columns.getValue("n").structure.inIndex, "a check constraint is not an index")
        assertEquals(3, columns.getValue("n").structure.scale)
        assertEquals(listOf(0, 1, 2, 3), columnsOf(table).map { it.structure.position })
    }

    private fun columnsOf(table: TableSnapshot) =
        FakeCatalog().plan(listOf(shop(table))).inserted.filter { it.kind == AssetKind.COLUMN }.sortedBy { it.structure.position }

    @Test
    fun `facts a connector read win over the ones derived from the type text, and ClickHouse is read its own way`() {
        val withFacts = columnOf("v", "weird").also { it.facts = TypeFacts("weird", byteLength = 99, charLength = 3) }
        val postgres = FakeCatalog().plan(listOf(shop(TableSnapshot("t", columns = listOf(withFacts, columnOf("i", "int8"))))))
        val byName = postgres.inserted.filter { it.kind == AssetKind.COLUMN }.associateBy { it.name }
        assertEquals(99L, byName.getValue("v").structure.byteLength)
        assertEquals(8L, byName.getValue("i").structure.byteLength)

        val tiny = TableSnapshot("t", columns = listOf(columnOf("i", "Int8")))
        val clickHouse = FakeCatalog(DatabaseEngine.CLICKHOUSE).plan(listOf(shop(tiny)))
        assertEquals(1L, clickHouse.inserted.single { it.kind == AssetKind.COLUMN }.structure.byteLength)

        val explicit = TableSnapshot("t", columns = listOf(columnOf("i", "integer").copy(byteLength = 7)))
        assertEquals(7L, FakeCatalog().plan(listOf(shop(explicit))).inserted.single { it.kind == AssetKind.COLUMN }.structure.byteLength)
    }

    // --- changes -------------------------------------------------------------------------------------------------------------

    @Test
    fun `a changed column reports the fields that changed and plans one history event`() {
        val catalog = FakeCatalog()
        catalog.import(shopSchema())
        val name = catalog.id("public.customers.name")
        val changed = CUSTOMERS_TABLE.copy(
            columns = CUSTOMERS_TABLE.columns.map {
                if (it.name == "name") columnOf("name", "character varying(100)", nullable = false, comment = "Full name") else it
            },
        )

        val plan = catalog.plan(listOf(shopSchema().copy(tables = listOf(changed, ORDERS_TABLE, ORDER_TOTALS_VIEW))))

        val change = plan.change(SyncAction.CHANGED, path("public", "customers", "name"))
        assertEquals(AssetKind.COLUMN, change.kind)
        assertEquals(
            mapOf(
                "changed" to "comment,dataType,nullable",
                "comment.to" to "Full name",
                "dataType.from" to "text",
                "dataType.to" to "character varying(100)",
                "nullable.from" to "true",
                "nullable.to" to "false",
            ),
            change.details,
        )
        assertEquals(1, plan.changes.size)
        assertEquals(AssetCounts(columns = 1), plan.summary.changed)
        assertEquals(listOf(name), plan.events.map { it.assetId })
        assertEquals(SyncAction.CHANGED, plan.events.single().action)
        assertEquals(change.details, plan.events.single().params)
        assertEquals(listOf(name), plan.updated.map { it.id })
        assertEquals(0, plan.summary.linksAdded + plan.summary.linksRemoved)
    }

    @Test
    fun `a changed table comment and default and generated flags are changes too`() {
        val catalog = FakeCatalog()
        catalog.import(shopSchema())
        val changed = CUSTOMERS_TABLE.copy(
            comment = "Buyers",
            type = TableType.TABLE,
            columns = CUSTOMERS_TABLE.columns.map {
                if (it.name == "email") columnOf("email", "character varying(200)", defaultExpression = "''", generated = true) else it
            },
        )

        val plan = catalog.plan(listOf(shopSchema().copy(tables = listOf(changed, ORDERS_TABLE, ORDER_TOTALS_VIEW))))

        val table = plan.change(SyncAction.CHANGED, path("public", "customers"))
        assertEquals(mapOf("changed" to "comment", "comment.from" to "People who buy", "comment.to" to "Buyers"), table.details)
        val email = plan.change(SyncAction.CHANGED, path("public", "customers", "email"))
        assertEquals("defaultExpression,generated", email.details["changed"])
        assertEquals("false", email.details["generated.from"])
        assertEquals(AssetCounts(tables = 1, columns = 1), plan.summary.changed)
    }

    @Test
    fun `a change nobody would call one is written without a line or an event`() {
        val catalog = FakeCatalog()
        catalog.import(shopSchema())
        val estimated = CUSTOMERS_TABLE.copy(rowEstimate = 5_000)
        val reordered = ORDERS_TABLE.copy(columns = ORDERS_TABLE.columns.reversed())

        val plan = catalog.plan(listOf(shopSchema().copy(tables = listOf(estimated, reordered, ORDER_TOTALS_VIEW))))

        assertEquals(emptyList(), plan.changes)
        assertEquals(emptyList(), plan.events)
        assertEquals(SyncSummary(), plan.summary)
        assertTrue(plan.updated.any { it.name == "customers" }, "the new estimate is stored")
        assertEquals(setOf("id", "total"), plan.updated.filter { it.parent?.name == "orders" }.map { it.name }.toSet(), "the moved columns")
    }

    @Test
    fun `changed keys are listed by name, and a change inside a key by the fact alone`() {
        val catalog = FakeCatalog()
        catalog.import(shopSchema())
        val rekeyed = CUSTOMERS_TABLE.copy(
            keys = listOf(pkOf("customers", "id"), KeySnapshot(KeyKind.INDEX, "customers_name_idx", listOf("name"))),
        )
        val first = catalog.plan(listOf(shopSchema().copy(tables = listOf(rekeyed, ORDERS_TABLE, ORDER_TOTALS_VIEW))))
        val keys = first.change(SyncAction.CHANGED, path("public", "customers"))
        assertEquals(
            mapOf("changed" to "keys", "keys.added" to "INDEX customers_name_idx", "keys.removed" to "UNIQUE customers_email_key"),
            keys.details,
        )
        assertEquals(listOf("customers"), first.rekeyed.map { it.name })

        val sameNamesOtherColumns = ORDERS_TABLE.copy(keys = listOf(pkOf("orders", "id", "customer_id")))
        val second = catalog.plan(listOf(shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, sameNamesOtherColumns, ORDER_TOTALS_VIEW))))
        assertEquals(mapOf("changed" to "keys"), second.change(SyncAction.CHANGED, path("public", "orders")).details)
        assertEquals(listOf("orders"), second.rekeyed.map { it.name })
    }

    // --- identity ------------------------------------------------------------------------------------------------------------

    private fun identified(): FakeCatalog {
        val orders = ORDERS_TABLE.withIds("200", "1", "2", "3")
        val customers = CUSTOMERS_TABLE.withIds("100", "11", "12", "13")
        return FakeCatalog().also {
            it.import(
                SchemaSnapshot("public", tables = listOf(customers, orders, ORDER_TOTALS_VIEW)).also { schema -> schema.externalId = "9" },
            )
        }
    }

    @Test
    fun `a table renamed in the database keeps its identity, its links and its place`() {
        val catalog = identified()
        val before = catalog.id("public.orders")
        val renamed = ORDERS_TABLE.copy(name = "purchases").withIds("200", "1", "2", "3")
        val view = ORDER_TOTALS_VIEW.copy(derivedFrom = listOf(TableName(null, "purchases")))
        val customers = CUSTOMERS_TABLE.withIds("100", "11", "12", "13")

        val plan = catalog.plan(listOf(SchemaSnapshot("public", tables = listOf(customers, renamed, view)).also { it.externalId = "9" }))

        assertEquals(listOf(before), plan.renamed.map { it.id }, "the renamed node is the stored table, not a new one")
        assertEquals(
            SyncChange(
                SyncAction.RENAMED, AssetKind.TABLE, path("public", "purchases"),
                mapOf("name.from" to "orders", "name.to" to "purchases"),
            ),
            plan.change(SyncAction.RENAMED, path("public", "purchases")),
        )
        assertEquals(AssetCounts(tables = 1), plan.summary.renamed)
        assertEquals(SyncAction.RENAMED, plan.events.single().action)
        assertEquals(before, plan.events.single().assetId)
        assertTrue(plan.removed.isEmpty() && plan.inserted.isEmpty(), "nothing was dropped or added")
        assertEquals(0, plan.summary.linksAdded + plan.summary.linksRemoved, "the links follow the identity")
        assertEquals(listOf("purchases"), plan.updated.map { it.name })
    }

    @Test
    fun `a column renamed inside its table keeps its identity`() {
        val catalog = identified()
        val total = catalog.id("public.orders.total")
        val renamedColumns = ORDERS_TABLE.columns.map { if (it.name == "total") columnOf("grand_total", "numeric(10,2)") else it }
        val orders = ORDERS_TABLE.copy(columns = renamedColumns).withIds("200", "1", "2", "3")

        val renumbered = CUSTOMERS_TABLE.withIds("100", "11", "12", "13")
        val plan = catalog.plan(listOf(SchemaSnapshot("public", tables = listOf(renumbered, orders, ORDER_TOTALS_VIEW))))

        assertEquals(listOf(total), plan.renamed.map { it.id })
        assertEquals(
            mapOf("name.from" to "total", "name.to" to "grand_total"),
            plan.change(SyncAction.RENAMED, path("public", "orders", "grand_total")).details,
        )
        assertTrue(plan.removed.isEmpty() && plan.inserted.isEmpty())
    }

    @Test
    fun `a schema renamed in the database keeps its identity`() {
        val catalog = identified()
        val schema = catalog.id("public")
        val tables = listOf(CUSTOMERS_TABLE.withIds("100", "11", "12", "13"), ORDERS_TABLE.withIds("200", "1", "2", "3"), ORDER_TOTALS_VIEW)

        val plan = catalog.plan(listOf(SchemaSnapshot("app", tables = tables).also { it.externalId = "9" }))

        assertEquals(listOf(schema), plan.renamed.map { it.id })
        assertEquals(AssetCounts(schemas = 1), plan.summary.renamed)
        assertTrue(plan.removed.isEmpty())
    }

    @Test
    fun `an engine identity that now names something else is not a rename`() {
        val catalog = FakeCatalog()
        val old = TableSnapshot("t1", columns = "abcd".map { columnOf(it.toString(), "integer") }).also { it.externalId = "5" }
        catalog.import(shop(old))
        val unrelated = TableSnapshot("t2", columns = "wxyz".map { columnOf(it.toString(), "integer") }).also { it.externalId = "5" }

        val plan = catalog.plan(listOf(shop(unrelated)))

        assertTrue(plan.renamed.isEmpty())
        assertEquals(setOf(SyncAction.REMOVED, SyncAction.ADDED), plan.changes.map { it.action }.toSet())
        assertEquals("t1", plan.removed.single { it.kind == AssetKind.TABLE }.name)
        assertTrue(plan.inserted.any { it.name == "t2" })
    }

    @Test
    fun `a column is renamed only inside a table that is itself the same one`() {
        val catalog = FakeCatalog()
        val before = TableSnapshot("t", columns = listOf(columnOf("a", "integer").also { it.externalId = "1" }, columnOf("b", "integer")))
        catalog.import(shop(before.also { it.externalId = "7" }))
        val restoredElsewhere = TableSnapshot(
            "t",
            columns = listOf(columnOf("c", "integer").also { it.externalId = "1" }, columnOf("b", "integer")),
        )
        restoredElsewhere.externalId = "8"

        val plan = catalog.plan(listOf(shop(restoredElsewhere)))

        assertTrue(plan.renamed.isEmpty(), "the table's identity changed, so the column's number means nothing")
        assertEquals(setOf("a"), plan.removed.filter { it.kind == AssetKind.COLUMN }.map { it.name }.toSet())
        assertEquals(setOf("c"), plan.inserted.filter { it.kind == AssetKind.COLUMN }.map { it.name }.toSet())
    }

    // --- removal and return --------------------------------------------------------------------------------------------------

    @Test
    fun `what disappeared is marked removed with its whole subtree and one event`() {
        val catalog = FakeCatalog()
        catalog.import(shopSchema())
        val view = catalog.id("public.order_totals")
        val total = catalog.id("public.orders.total")
        val without = ORDERS_TABLE.copy(columns = ORDERS_TABLE.columns.filter { it.name != "total" })

        val plan = catalog.plan(listOf(shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, without))))

        assertEquals(
            SyncChange(SyncAction.REMOVED, AssetKind.TABLE, path("public", "order_totals"), mapOf("columns" to "2")),
            plan.change(SyncAction.REMOVED, path("public", "order_totals")),
        )
        assertEquals(emptyMap(), plan.change(SyncAction.REMOVED, path("public", "orders", "total")).details)
        assertEquals(AssetCounts(tables = 1, columns = 3), plan.summary.removed)
        assertEquals(setOf(view, total), plan.events.filter { it.action == SyncAction.REMOVED }.map { it.assetId }.toSet())
        assertEquals(4, plan.removed.size, "the view, its two columns, and the column")
        assertTrue(plan.inserted.isEmpty())
        assertEquals(0, plan.summary.linksRemoved, "a removed view keeps its lineage link")
    }

    @Test
    fun `what comes back is restored under its old identity, one line for the table and none for its columns`() {
        val catalog = FakeCatalog()
        catalog.import(shopSchema())
        val view = catalog.id("public.order_totals")
        val viewColumn = catalog.id("public.order_totals.total")
        catalog.import(shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, ORDERS_TABLE)))
        assertNull(catalog.find("public.order_totals"))

        val plan = catalog.plan(listOf(shopSchema()))

        assertEquals(
            SyncChange(SyncAction.RESTORED, AssetKind.TABLE, path("public", "order_totals"), mapOf("columns" to "2")),
            plan.change(SyncAction.RESTORED, path("public", "order_totals")),
        )
        assertEquals(1, plan.changes.size)
        assertEquals(AssetCounts(tables = 1, columns = 2), plan.summary.restored)
        assertEquals(listOf(view), plan.events.map { it.assetId })
        assertEquals(SyncAction.RESTORED, plan.events.single().action)
        assertTrue(plan.updated.mapNotNull { it.id }.containsAll(listOf(view, viewColumn)))
        assertTrue(plan.inserted.isEmpty(), "restored, not added again")
        assertEquals(0, plan.summary.linksAdded, "the lineage link was kept while the view was away")
    }

    @Test
    fun `a column that returns alone is restored and one that was never there is added`() {
        val catalog = FakeCatalog()
        catalog.import(shopSchema())
        val total = catalog.id("public.orders.total")
        val without = ORDERS_TABLE.copy(columns = ORDERS_TABLE.columns.filter { it.name != "total" })
        catalog.import(shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, without, ORDER_TOTALS_VIEW)))
        val extra = columnOf("note", "text")

        val widened = ORDERS_TABLE.copy(columns = ORDERS_TABLE.columns + extra)
        val plan = catalog.plan(listOf(shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, widened, ORDER_TOTALS_VIEW))))

        assertEquals(emptyMap(), plan.change(SyncAction.RESTORED, path("public", "orders", "total")).details)
        assertEquals(total, plan.events.single { it.action == SyncAction.RESTORED }.assetId)
        assertEquals(emptyMap(), plan.change(SyncAction.ADDED, path("public", "orders", "note")).details)
        assertEquals(AssetCounts(columns = 1), plan.summary.added)
        assertEquals(AssetCounts(columns = 1), plan.summary.restored)
    }

    @Test
    fun `a returning table brings back only the columns that returned with it`() {
        val catalog = FakeCatalog()
        catalog.import(shopSchema())
        catalog.import(shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, ORDERS_TABLE)))
        val narrower = ORDER_TOTALS_VIEW.copy(columns = listOf(columnOf("customer_id", "integer"), columnOf("brand_new", "text")))

        val plan = catalog.plan(listOf(shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, ORDERS_TABLE, narrower))))

        assertEquals(AssetCounts(tables = 1, columns = 1), plan.summary.restored)
        assertEquals(AssetCounts(columns = 1), plan.summary.added)
        assertEquals(listOf("brand_new"), plan.inserted.map { it.name })
        assertEquals(1, plan.changes.count { it.action == SyncAction.RESTORED })
    }

    // --- partial documents ---------------------------------------------------------------------------------------------------

    private fun twoSchemas(): FakeCatalog = FakeCatalog().also {
        it.import(
            shop(CUSTOMERS_TABLE),
            shop(TableSnapshot("events", columns = listOf(columnOf("at", "timestamp"), columnOf("kind", "text"))), schema = "analytics"),
        )
    }

    @Test
    fun `a document without complete leaves the schemas it does not mention alone`() {
        val plan = twoSchemas().plan(listOf(shop(CUSTOMERS_TABLE)), complete = false)
        assertNothingToDo(plan)
    }

    @Test
    fun `a document with complete removes the schemas it does not mention`() {
        val catalog = twoSchemas()
        val analytics = catalog.id("analytics")

        val plan = catalog.plan(listOf(shop(CUSTOMERS_TABLE)), complete = true)

        assertEquals(
            SyncChange(SyncAction.REMOVED, AssetKind.SCHEMA, path("analytics"), mapOf("tables" to "1", "columns" to "2")),
            plan.change(SyncAction.REMOVED, path("analytics")),
        )
        assertEquals(AssetCounts(schemas = 1, tables = 1, columns = 2), plan.summary.removed)
        assertEquals(analytics, plan.events.single().assetId)
    }

    @Test
    fun `a table missing from a schema the document does mention is removed even without complete`() {
        val catalog = twoSchemas()
        val plan = catalog.plan(listOf(shop()), complete = false)

        assertEquals(setOf("customers"), plan.removed.filter { it.kind == AssetKind.TABLE }.map { it.name }.toSet())
        assertEquals(null, plan.changes.firstOrNull { it.path == path("analytics") })
    }

    // --- links ---------------------------------------------------------------------------------------------------------------

    private fun refused(block: () -> Unit): ConnectorException = assertFailsWith<ConnectorException> { block() }.also {
        assertEquals(ConnectionProblem.INVALID_DOCUMENT, it.problem)
    }

    @Test
    fun `a reference to an unknown table, an unknown column or an unknown view source is refused`() {
        val catalog = FakeCatalog()
        val toNowhere = TableSnapshot("a", columns = listOf(columnOf("x", "integer")), references = listOf(fkOf("fk", "x", "missing")))
        assertTrue(refused { catalog.plan(listOf(shop(toNowhere))) }.detail!!.contains("refers to an unknown table: missing"))

        val badColumn = TableSnapshot("a", columns = listOf(columnOf("x", "integer")), references = listOf(fkOf("fk", "x", "a", "nope")))
        assertTrue(refused { catalog.plan(listOf(shop(badColumn))) }.detail!!.contains("unknown column"))

        val view = TableSnapshot("v", type = TableType.VIEW, derivedFrom = listOf(TableName("other", "t")))
        assertTrue(refused { catalog.plan(listOf(shop(view))) }.detail!!.contains("reads an unknown table: t"))
    }

    @Test
    fun `a reference may point into a schema the document leaves out, as long as the catalog has an active table there`() {
        val catalog = twoSchemas()
        val kindColumn = catalog.id("analytics.events.kind")
        val pointing = TableSnapshot(
            "audit", columns = listOf(columnOf("kind", "text")),
            references = listOf(fkOf("audit_fk", "kind", "events", "kind", targetSchema = "analytics")),
        )

        val plan = catalog.plan(listOf(shop(CUSTOMERS_TABLE, pointing)), complete = false)
        assertEquals(kindColumn, plan.linksAdded.single().target.id)

        assertEquals(
            ConnectionProblem.INVALID_DOCUMENT,
            refused { catalog.plan(listOf(shop(CUSTOMERS_TABLE, pointing)), complete = true) }.problem,
        )
        val unknownTable = pointing.copy(references = listOf(fkOf("audit_fk", "kind", "nothing", "kind", targetSchema = "analytics")))
        refused { catalog.plan(listOf(shop(CUSTOMERS_TABLE, unknownTable)), complete = false) }
        val unknownSchema = pointing.copy(references = listOf(fkOf("audit_fk", "kind", "events", "kind", targetSchema = "nothing")))
        refused { catalog.plan(listOf(shop(CUSTOMERS_TABLE, unknownSchema)), complete = false) }
    }

    @Test
    fun `a reference to a table the catalog has removed is refused`() {
        val catalog = twoSchemas()
        catalog.import(shop(CUSTOMERS_TABLE), shop(schema = "analytics"))
        val pointing = TableSnapshot(
            "audit", columns = listOf(columnOf("kind", "text")),
            references = listOf(fkOf("audit_fk", "kind", "events", "kind", targetSchema = "analytics")),
        )
        refused { catalog.plan(listOf(shop(CUSTOMERS_TABLE, pointing)), complete = false) }
    }

    @Test
    fun `a composite key is one link per column pair in key order and compares by constraint name`() {
        val parent = TableSnapshot("p", columns = listOf(columnOf("a", "integer"), columnOf("b", "integer")))
        val child = TableSnapshot(
            "c", columns = listOf(columnOf("x", "integer"), columnOf("y", "integer")),
            references = listOf(ReferenceSnapshot("c_fk", listOf("x", "y"), null, "p", listOf("a", "b"))),
        )
        val catalog = FakeCatalog()
        val first = catalog.import(shop(parent, child))
        assertEquals(listOf(0, 1), first.linksAdded.map { it.position })
        assertEquals(listOf("x", "y"), first.linksAdded.map { it.source.name })
        assertEquals(listOf("a", "b"), first.linksAdded.map { it.target.name })
        assertEquals(setOf("c_fk"), first.linksAdded.map { it.constraintName }.toSet())
        assertNothingToDo(catalog.plan(listOf(shop(parent, child))))

        val renamed = child.copy(references = listOf(ReferenceSnapshot("c_fk2", listOf("x", "y"), null, "p", listOf("a", "b"))))
        val plan = catalog.plan(listOf(shop(parent, renamed)))
        assertEquals(2, plan.linksAdded.size)
        assertEquals(2, plan.linksRemoved.size)
        assertEquals(2, plan.summary.linksAdded)
        assertEquals(2, plan.summary.linksRemoved)
    }

    @Test
    fun `a foreign key that is dropped removes exactly its link, an unnamed one is a link with an empty constraint name`() {
        val catalog = FakeCatalog()
        catalog.import(shopSchema())
        val dropped = ORDERS_TABLE.copy(references = emptyList())

        val plan = catalog.plan(listOf(shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, dropped, ORDER_TOTALS_VIEW))))

        assertEquals(1, plan.linksRemoved.size)
        assertEquals(1, plan.summary.linksRemoved)
        assertEquals(0, plan.summary.linksAdded)
        assertTrue(plan.changes.none { it.action == SyncAction.REMOVED }, "a link is counted, not listed")

        val unnamed = ORDERS_TABLE.copy(
            references = listOf(ReferenceSnapshot(null, listOf("customer_id"), null, "customers", listOf("id"))),
        )
        val again = catalog.plan(listOf(shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, unnamed, ORDER_TOTALS_VIEW))))
        assertEquals("", again.linksAdded.single().constraintName)
        assertEquals(1, again.linksRemoved.size)
    }

    @Test
    fun `a key from a column to itself says nothing and a repeated key is one link`() {
        val table = TableSnapshot(
            "t", columns = listOf(columnOf("id", "integer"), columnOf("parent_id", "integer")),
            references = listOf(
                fkOf("self", "id", "t", "id"),
                fkOf("tree", "parent_id", "t", "id"),
                fkOf("tree", "parent_id", "t", "id"),
            ),
        )
        val plan = FakeCatalog().plan(listOf(shop(table)))
        assertEquals(listOf("tree"), plan.linksAdded.map { it.constraintName })
        assertEquals("parent_id", plan.linksAdded.single().source.name)
    }

    @Test
    fun `a link of a table the import does not speak of is left as it is`() {
        val catalog = FakeCatalog()
        val inAnalytics = TableSnapshot(
            "b", columns = listOf(columnOf("id", "integer"), columnOf("a_id", "integer")),
            references = listOf(fkOf("b_a", "a_id", "a")),
        )
        val a = TableSnapshot("a", columns = listOf(columnOf("id", "integer")))
        catalog.import(shop(a, inAnalytics), shop(a, inAnalytics, schema = "analytics"))
        assertEquals(2, catalog.linkCount())

        val partial = catalog.plan(listOf(shop(a, inAnalytics.copy(references = emptyList()))), complete = false)
        assertEquals(1, partial.linksRemoved.size, "only the link of the table the document describes")

        val withoutTable = catalog.plan(listOf(shop(a)), complete = false)
        assertEquals(0, withoutTable.linksRemoved.size, "the removed table keeps its link, inactive until it returns")
    }

    @Test
    fun `an extra view source adds only its own link`() {
        val catalog = FakeCatalog()
        catalog.import(shopSchema())
        val view = ORDER_TOTALS_VIEW.copy(derivedFrom = listOf(TableName(null, "orders"), TableName("public", "customers")))
        val plan = catalog.plan(listOf(shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, ORDERS_TABLE, view))))
        assertEquals(listOf(LinkKind.DERIVED_FROM), plan.linksAdded.map { it.kind })
        assertEquals("customers", plan.linksAdded.single().target.name)
    }

    /** The view on orders, its total made [how] from the column [from] of a table. */
    private fun totals(how: LinkTransformation?, from: String = "total", table: String = "orders") = shopSchema().copy(
        tables = listOf(
            CUSTOMERS_TABLE, ORDERS_TABLE,
            ORDER_TOTALS_VIEW.copy(
                columns = listOf(
                    columnOf("customer_id", "integer").copy(derivedFrom = listOf(ColumnSource(null, "orders", "customer_id", COPY))),
                    columnOf("total", "numeric").copy(derivedFrom = listOf(ColumnSource("public", table, from, how))),
                ),
            ),
        ),
    )

    @Test
    fun `the sources of a view's columns become links, beside the one of the view`() {
        val catalog = FakeCatalog()
        val plan = catalog.plan(listOf(totals(AGGREGATED)))
        assertEquals(
            setOf("order_totals>orders null", "customer_id>customer_id COPY", "total>total AGGREGATED"),
            plan.linksAdded.filter { it.kind == LinkKind.DERIVED_FROM }
                .map { "${it.source.name}>${it.target.name} ${it.transformation}" }.toSet(),
        )
        catalog.import(totals(AGGREGATED))
        val again = catalog.plan(listOf(totals(AGGREGATED)))
        assertEquals(0 to 0, again.linksAdded.size to again.linksRemoved.size)
        assertEquals(emptyList(), again.changes)
    }

    @Test
    fun `a view that computes a column in another way, or from another one, has changed`() {
        val catalog = FakeCatalog()
        catalog.import(totals(AGGREGATED))

        val copied = catalog.plan(listOf(totals(COPY)))
        assertEquals(1 to 1, copied.linksAdded.size to copied.linksRemoved.size)
        assertEquals(mapOf("changed" to "derivedFrom"), copied.changes.single().details)

        val fromId = catalog.plan(listOf(totals(AGGREGATED, from = "id")))
        assertEquals(
            mapOf(
                "changed" to "derivedFrom",
                "derivedFrom.added" to "total → public.orders.id", "derivedFrom.removed" to "total → public.orders.total",
            ),
            fromId.changes.single().details,
        )
    }

    @Test
    fun `the first sources of a view's columns are learned and no change`() {
        val catalog = FakeCatalog()
        catalog.import(shopSchema())
        val learned = catalog.plan(listOf(totals(AGGREGATED)))
        assertEquals(2, learned.summary.linksAdded)
        assertEquals(emptyList(), learned.changes)
    }

    @Test
    fun `a source of a column that is not there is refused`() {
        val catalog = FakeCatalog()
        val table = refused { catalog.plan(listOf(totals(COPY, table = "missing"))) }.detail.orEmpty()
        assertTrue("order_totals.total comes from an unknown table: missing" in table, table)
        val column = refused { catalog.plan(listOf(totals(COPY, from = "nope"))) }.detail.orEmpty()
        assertTrue("comes from an unknown column" in column && "orders.nope" in column, column)
    }

    @Test
    fun `values learned about an unchanged type are written and not reported as a change`() {
        fun table(values: List<String>?, type: String = "state") =
            shop(TableSnapshot("t", columns = listOf(columnOf("state", type, allowedValues = values))))
        val catalog = FakeCatalog()
        catalog.import(table(null))

        val learned = catalog.plan(listOf(table(listOf("new"))))
        assertEquals(emptyList(), learned.changes)
        assertEquals(emptyList(), learned.events)
        assertEquals("""["new"]""", learned.updated.single().structure.allowedValues)

        val retyped = catalog.plan(listOf(table(listOf("new"), "other")))
        assertEquals("dataType,allowedValues", retyped.changes.single().details["changed"])
    }

    @Test
    fun `assets are written in chunks of so many rows or so much text`() {
        fun nodes(number: Int, text: String? = null) =
            List(number) { Node(AssetKind.COLUMN, "c$it", null, Structure(allowedValues = text)) }
        fun sizes(nodes: List<Node>) = nodes.chunks().map { it.size }.toList()
        assertEquals(emptyList(), sizes(emptyList()))
        assertEquals(listOf(2_000, 2_000, 1), sizes(nodes(4_001)))
        assertEquals(listOf(200, 200, 100), sizes(nodes(500, "x".repeat(10_000))), "a long enumeration many columns share")
        assertEquals(listOf(1, 1), sizes(nodes(2, "x".repeat(3_000_000))))
        assertEquals(nodes(4_001).map { it.name }, nodes(4_001).chunks().flatten().map { it.name }.toList())
    }

    // --- the cap on listed changes -------------------------------------------------------------------------------------------

    @Test
    fun `only the first thousand changes are listed and every one is counted`() {
        val catalog = FakeCatalog()
        catalog.import(shop())
        val tables = (1..1_200).map { TableSnapshot("t%04d".format(it)) }

        val plan = catalog.plan(listOf(shop(*tables.toTypedArray())))

        assertEquals(1_200, plan.changesTotal)
        assertEquals(SyncPlan.MAX_STORED_CHANGES, plan.changes.size)
        assertEquals(path("public", "t0001"), plan.changes.first().path)
        assertEquals(path("public", "t1000"), plan.changes.last().path)
        assertEquals(1_200, plan.summary.added.tables)
        assertEquals(1_200, plan.inserted.size)
    }

    @Test
    fun `the plan lists changes in the order of the document`() {
        val catalog = FakeCatalog()
        catalog.import(shop(CUSTOMERS_TABLE))
        val plan = catalog.plan(listOf(shop(ORDERS_TABLE, CUSTOMERS_TABLE.copy(comment = "x"), TableSnapshot("a_new"))))
        assertContentEquals(
            listOf(path("public", "orders"), path("public", "customers"), path("public", "a_new")),
            plan.changes.map { it.path }.filter { it.count { c -> c == '.' } == 2 },
        )
    }
}
