package ch.nokillswit

import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.connectors.ColumnSource
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.ConnectorException
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableName
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.sync.ImportContent
import ch.nokillswit.sync.LeftOut
import ch.nokillswit.sync.SyncAction
import ch.nokillswit.sync.SyncPlan
import ch.nokillswit.sync.SyncSummary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * What an import brings when it is entered by a `write` key (`ImportContent.STRUCTURE`): the structure and the foreign keys, never a
 * comment or `derivedFrom` lineage, and what the catalog has of both is neither changed nor removed nor reported. The planner is
 * pure, so the catalog stands in memory (`FakeCatalog`); `McpImportContentTest` runs the same through the tool.
 */
class SyncStructureOnlyTest {
    private val structure = ImportContent.STRUCTURE

    /** The shop of the fixtures with a comment on a column of orders and the view's columns computed [how] from orders. */
    private fun shop(
        how: LinkTransformation? = LinkTransformation.AGGREGATED,
        comment: String? = "Main schema",
        customers: String? = "People who buy",
        total: String? = "Gross",
        viewReadsOrders: Boolean = true,
    ): SchemaSnapshot {
        val orders = ORDERS_TABLE.copy(
            columns = ORDERS_TABLE.columns.map { if (it.name == "total") it.copy(comment = total) else it },
        )
        val view = ORDER_TOTALS_VIEW.copy(
            derivedFrom = if (viewReadsOrders) listOf(TableName(null, "orders")) else emptyList(),
            columns = listOf(
                columnOf("customer_id", "integer").copy(derivedFrom = listOf(ColumnSource(null, "orders", "customer_id", how))),
                columnOf("total", "numeric").copy(derivedFrom = listOf(ColumnSource(null, "orders", "total", how))),
            ),
        )
        return SchemaSnapshot("public", comment, listOf(CUSTOMERS_TABLE.copy(comment = customers), orders, view))
    }

    private fun SyncPlan.assertQuiet() {
        assertEquals(SyncSummary(), summary)
        assertEquals(emptyList(), changes)
        assertEquals(emptyList(), events)
        assertTrue(updated.isEmpty() && inserted.isEmpty() && removed.isEmpty() && renamed.isEmpty(), "nothing to write")
        assertTrue(linksAdded.isEmpty() && linksRemoved.isEmpty(), "no link written or removed")
    }

    private fun FakeCatalog.comments(): List<String> =
        assets.filter { it.structure.comment != null }.map { "${it.name}: ${it.structure.comment}" }.sorted()

    private fun FakeCatalog.lineage() = state().links.count { it.kind == LinkKind.DERIVED_FROM }

    @Test
    fun `a new table's comments and lineage are left out and counted, its foreign keys apply`() {
        val catalog = FakeCatalog()

        val plan = catalog.import(shop(), brings = structure)

        assertEquals(LeftOut(comments = 3, derivedFrom = 3), plan.leftOut, "the schema, a table and a column; the view and its two columns")
        assertEquals(listOf(LinkKind.REFERENCES), plan.linksAdded.map { it.kind }, "the foreign key is structure")
        assertEquals(emptyList(), catalog.comments(), "no asset has a comment")
        assertEquals(0, catalog.lineage())
        assertEquals(1, catalog.linkCount())
        assertEquals(8 + 3 + 1, plan.inserted.size, "everything else is as new as before: 8 columns, 3 tables, a schema")
        assertEquals(1, plan.summary.linksAdded, "the summary says what was written: the foreign key alone")
    }

    @Test
    fun `the same document with everything brings its comments and lineage and leaves nothing out`() {
        val catalog = FakeCatalog()

        val plan = catalog.import(shop(), brings = ImportContent.EVERYTHING)

        assertEquals(LeftOut(), plan.leftOut)
        assertEquals(listOf("Gross", "Main schema", "People who buy"), catalog.comments().map { it.substringAfter(": ") }.sorted())
        assertEquals(3, catalog.lineage())
        assertEquals(4, catalog.linkCount())
    }

    @Test
    fun `a stored comment and stored lineage survive an import that has other ones, none, or a table renamed`() {
        val catalog = FakeCatalog().also { it.import(shop(), brings = ImportContent.EVERYTHING) }
        val comments = catalog.comments()

        val other = catalog.plan(
            listOf(shop(LinkTransformation.COPY, "Other schema", "Another text", "Net", viewReadsOrders = false)),
            brings = structure,
        )
        other.assertQuiet()
        assertEquals(LeftOut(comments = 3, derivedFrom = 0), other.leftOut, "an edge the catalog has is not left out, in whatever way")

        val silent = shop(null, null, null, null, viewReadsOrders = false)
        val none = catalog.plan(listOf(silent.copy(tables = silent.tables.map { it.withoutLineage() })), brings = structure)
        none.assertQuiet()
        assertEquals(LeftOut(), none.leftOut)

        catalog.import(shop(LinkTransformation.COPY, "Other schema", "Another text", "Net"), brings = structure)
        assertEquals(comments, catalog.comments(), "the stored comments are the same after an import that had others")
        assertEquals(3, catalog.lineage())
    }

    private fun TableSnapshot.withoutLineage() = copy(columns = columns.map { it.copy(derivedFrom = emptyList()) })

    /** [schema] as an engine with identities would read it: every table and column has a number. */
    private fun SchemaSnapshot.identified(): SchemaSnapshot = copy(
        tables = tables.mapIndexed { t, table ->
            table.copy(columns = table.columns.mapIndexed { c, column -> column.copy().also { it.externalId = "$t.$c" } })
                .also { it.externalId = "$t" }
        },
    ).also { it.externalId = "9" }

    @Test
    fun `a renamed table keeps its comment and the lineage it is in, with the transformation of its columns`() {
        val catalog = FakeCatalog().also { it.import(shop().identified(), brings = ImportContent.EVERYTHING) }
        val comments = catalog.comments()
        val orders = catalog.id("public.orders")
        val renamed = shop(LinkTransformation.COPY, "Other", "Else", "Net").let { schema ->
            schema.copy(
                tables = schema.tables.map {
                    when (it.name) {
                        "orders" -> it.copy(name = "purchases")
                        "order_totals" -> it.copy(
                            derivedFrom = listOf(TableName(null, "purchases")),
                            columns = it.columns.map { c -> c.copy(derivedFrom = c.derivedFrom.map { s -> s.copy(table = "purchases") }) },
                        )
                        else -> it
                    }
                },
            )
        }.identified()

        val plan = catalog.plan(listOf(renamed), brings = structure)

        assertEquals(listOf(orders), plan.renamed.map { it.id }, "the stored table continues under its new name")
        assertEquals(emptyList(), plan.linksRemoved, "the lineage of the renamed table stays, whatever its transformation was")
        assertEquals(emptyList(), plan.linksAdded)
        assertEquals(listOf(SyncAction.RENAMED), plan.events.map { it.action }, "no CHANGED event for a comment or a lineage")
        assertTrue(plan.changes.none { it.mentions("comment") || it.mentions("derivedFrom") }, "${plan.changes}")
        catalog.import(renamed, brings = structure)
        assertEquals(comments.size, catalog.comments().size)
        assertEquals("Gross", catalog.assets.single { it.name == "total" && it.parentId == orders }.structure.comment, "its own comment")
        assertEquals(3, catalog.lineage())
    }

    private fun ch.nokillswit.sync.SyncChange.mentions(field: String) =
        details.any { (key, value) -> key.startsWith(field) || value.split(',').contains(field) }

    @Test
    fun `a table that is dropped and comes back keeps its stored comment, and what is dropped is removed as before`() {
        val catalog = FakeCatalog().also { it.import(shop(), brings = ImportContent.EVERYTHING) }

        val dropped = catalog.import(shop().let { it.copy(tables = it.tables.filter { t -> t.name == "customers" }) }, brings = structure)
        assertEquals(setOf("orders", "order_totals"), dropped.removed.filter { it.kind == AssetKind.TABLE }.map { it.name }.toSet())
        assertEquals(2, dropped.summary.removed.tables, "a view and a table the document leaves out are REMOVED as today")

        val back = catalog.import(shop(comment = "Other", customers = "Else", total = "Net"), brings = structure)
        assertEquals(2, back.summary.restored.tables)
        assertEquals(listOf("Gross", "Main schema", "People who buy"), catalog.comments().map { it.substringAfter(": ") }.sorted())
    }

    @Test
    fun `only what differs from the catalog is left out, so a rerun is quiet`() {
        val catalog = FakeCatalog().also { it.import(shop(), brings = ImportContent.EVERYTHING) }
        assertEquals(LeftOut(), catalog.plan(listOf(shop()), brings = structure).leftOut, "the same comments and the same lineage")

        val fresh = FakeCatalog().also { it.import(shop(comment = null, customers = null, total = null), brings = structure) }
        val first = fresh.plan(listOf(shop()), brings = structure).leftOut
        assertEquals(LeftOut(comments = 3, derivedFrom = 3), first, "nothing of it is in the catalog")
        fresh.describe("public.customers", "People who buy")
        fresh.describe("public", "  Main schema ")
        fresh.enterLineage("public.order_totals", "public.orders")
        assertEquals(
            LeftOut(comments = 1, derivedFrom = 2),
            fresh.plan(listOf(shop()), brings = structure).leftOut,
            "the description counts as the comment, a person's edge as an edge",
        )
    }

    @Test
    fun `a derivedFrom that leads nowhere is still the document's mistake`() {
        val broken = shop().let { schema ->
            val dropped = TableName(null, "nowhere")
            schema.copy(tables = schema.tables.map { if (it.name == "order_totals") it.copy(derivedFrom = listOf(dropped)) else it })
        }
        for (brings in ImportContent.entries) {
            val failure = assertFailsWith<ConnectorException> { FakeCatalog().plan(listOf(broken), brings = brings) }
            assertEquals(ConnectionProblem.INVALID_DOCUMENT, failure.problem)
        }
        val source = ColumnSource(null, "orders", "nowhere", null)
        val column = shop().let { schema ->
            val view = schema.tables.single { it.name == "order_totals" }
            schema.copy(tables = schema.tables - view + view.copy(columns = view.columns.map { it.copy(derivedFrom = listOf(source)) }))
        }
        assertFailsWith<ConnectorException> { FakeCatalog().plan(listOf(column), brings = structure) }
    }

    @Test
    fun `an import with everything changes a comment and a lineage as before`() {
        val catalog = FakeCatalog().also { it.import(shop(), brings = ImportContent.EVERYTHING) }

        val plan = catalog.plan(listOf(shop(LinkTransformation.COPY, "Other", "Else", total = null)), brings = ImportContent.EVERYTHING)

        assertTrue(plan.changes.any { it.mentions("comment") }, "${plan.changes}")
        assertEquals(2, plan.linksAdded.size)
        assertEquals(2, plan.linksRemoved.size)
        assertEquals(LeftOut(), plan.leftOut)
    }
}
