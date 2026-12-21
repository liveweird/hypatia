package ch.nokillswit

import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.KeyKind
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.TableType
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.catalog.ToadieReferenceRequest
import ch.nokillswit.connectors.TableName
import io.ktor.client.HttpClient
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One catalog with something of everything, built once per test JVM through the REST surface and read by the query tests. Two
 * databases, `D` (PostgreSQL, four schemas of tables, a view, foreign keys) and `W` (MySQL, a warehouse copy of it):
 *
 * ```
 * D.public.customers      id* email~ full_name birth_date ssn created_at        (* primary key, ~ unique)
 * D.public.orders         id* customer_id>customers.id total status note placed_at(index)
 * D.public.order_items    order_id*>orders.id product_id*>products.id qty unit_price
 * D.public.products       id* sku~ title price
 * D.public.customer_emails (view of customers)  email id
 * D.audit.login_events    id customer_id email at          (customer_id references customers.id, entered by a person)
 * D.audit.customers_copy  id email                         (duplicates customers.id and email; login_events.email duplicates it)
 * D.empty                 (no tables)
 * W.dw.dim_customer       customer_id email full_name      (customer_id and email derived from customers)
 * W.dw.fact_orders        order_id customer_id             (customer_id derived from dim_customer, the table from orders)
 * ```
 *
 * `D.public.legacy_orders` was imported and dropped again: removed assets must stay out of every answer.
 * Queries name the databases as `@D` and `@W`; paths in expectations are written the same way.
 */
class DenseCatalog private constructor(val d: String, val w: String, val ids: Map<String, UInt>, val databaseIds: Pair<UInt, UInt>) {

    /** The query with `@D` and `@W` replaced by the unique names. */
    fun q(text: String): String = text.replace("@D", d).replace("@W", w)

    /** A path as the catalog answers it, with the unique names replaced by `@D` and `@W`. */
    fun pretty(path: String): String = when {
        path == d -> "@D"
        path == w -> "@W"
        path.startsWith("$d.") -> "@D" + path.removePrefix(d)
        path.startsWith("$w.") -> "@W" + path.removePrefix(w)
        else -> path
    }

    private val pathsById: Map<UInt, String> by lazy { ids.entries.associate { it.value to it.key } }

    /** The `@D.public.orders`-style path of the asset [id], which has to be one the catalog knows. */
    fun pathOf(id: UInt): String = pathsById[id] ?: error("no asset $id in the dense catalog")

    /** The asset at `@D.public.orders`-style [path]. */
    fun id(path: String): UInt = ids[path] ?: error("no asset $path in the dense catalog")

    companion object {
        private val lock = Mutex()
        private var built: DenseCatalog? = null

        /** Builds the catalog the first time, with an ADMIN [admin] client, and reuses it afterwards. */
        suspend fun ensure(admin: HttpClient): DenseCatalog = lock.withLock { built ?: build(admin).also { built = it } }

        private suspend fun build(admin: HttpClient): DenseCatalog {
            val d = uniqueDatabaseName("qd")
            val w = uniqueDatabaseName("qw")
            val warehouse = admin.addDatabase(w, DatabaseEngine.MYSQL)
            val shop = admin.addDatabase(d)
            admin.importSchemas(shop.id, publicSchema(withLegacy = true), auditSchema(), schema("empty", comment = "Nothing here"))
            admin.importSchemas(shop.id, publicSchema(withLegacy = false))
            admin.importSchemas(warehouse.id, warehouseSchema())

            val assets = admin.assetsBelow(shop.id) + admin.assetsBelow(warehouse.id).mapKeys { "@W." + it.key }
            val ids = assets.entries.associate { (path, asset) -> (if (path.startsWith("@W.")) path else "@D.$path") to asset.id } +
                mapOf("@D" to shop.assetId, "@W" to warehouse.assetId)
            val catalog = DenseCatalog(d, w, ids, shop.id to warehouse.id)
            catalog.annotateAll(admin)
            catalog.linkAll(admin)
            return catalog
        }

        private fun publicSchema(withLegacy: Boolean) = schema(
            "public",
            tbl(
                "customers",
                col("id", "bigint", nullable = false),
                col("email", "character varying(255)"),
                col("full_name", "varchar(100)"),
                col("birth_date", "date"),
                col("ssn", "char(11)"),
                col("created_at", "timestamptz", default = "now()"),
                comment = "People who buy",
                rowEstimate = 1000,
                keys = listOf(key(KeyKind.PRIMARY_KEY, "pk_customers", "id"), key(KeyKind.UNIQUE, "uq_customers_email", "email")),
            ),
            tbl(
                "orders",
                col("id", "bigint", nullable = false),
                col("customer_id", "bigint", nullable = false),
                col("total", "numeric(12,2)", generated = true),
                col("status", "character varying(20)", default = "'new'::character varying"),
                col("note", "text", comment = "Free text"),
                col("placed_at", "timestamptz"),
                comment = "Orders placed by customers",
                rowEstimate = 50_000,
                keys = listOf(key(KeyKind.PRIMARY_KEY, "pk_orders", "id"), key(KeyKind.INDEX, "ix_orders_placed", "placed_at")),
                references = listOf(fk("fk_orders_customer", "customer_id", "customers", "id")),
            ),
            tbl(
                "order_items",
                col("order_id", "bigint", nullable = false),
                col("product_id", "integer", nullable = false),
                col("qty", "smallint"),
                col("unit_price", "numeric(10,2)"),
                rowEstimate = 120_000,
                keys = listOf(key(KeyKind.PRIMARY_KEY, "pk_order_items", "order_id", "product_id")),
                references = listOf(
                    fk("fk_items_order", "order_id", "orders", "id"),
                    fk("fk_items_product", "product_id", "products", "id"),
                ),
            ),
            tbl(
                "products",
                col("id", "integer", nullable = false),
                col("sku", "varchar(32)"),
                col("title", "varchar(200)"),
                col("price", "numeric(10,2)"),
                rowEstimate = 200,
                keys = listOf(key(KeyKind.PRIMARY_KEY, "pk_products", "id"), key(KeyKind.UNIQUE, "uq_products_sku", "sku")),
            ),
            tbl(
                "customer_emails",
                col("email", "character varying(255)"),
                col("id", "bigint"),
                type = TableType.VIEW,
                derivedFrom = listOf(TableName(table = "customers")),
            ),
            *(if (withLegacy) arrayOf(legacyOrders()) else emptyArray()),
        )

        private fun legacyOrders() = tbl(
            "legacy_orders",
            col("id", "bigint"),
            col("customer_id", "bigint"),
            references = listOf(fk("fk_legacy_customer", "customer_id", "customers", "id")),
        )

        private fun auditSchema() = schema(
            "audit",
            tbl(
                "login_events",
                col("id", "bigint"),
                col("customer_id", "bigint"),
                col("email", "character varying(255)"),
                col("at", "timestamptz"),
            ),
            tbl("customers_copy", col("id", "bigint"), col("email", "character varying(255)")),
        )

        private fun warehouseSchema() = schema(
            "dw",
            tbl("dim_customer", col("customer_id", "bigint"), col("email", "varchar(255)"), col("full_name", "text")),
            tbl("fact_orders", col("order_id", "bigint"), col("customer_id", "bigint")),
        )
    }

    private suspend fun annotateAll(admin: HttpClient) {
        admin.annotate(id("@D.public.customers"), listOf("internal"), "Customer master data", DataOrigin.MANUAL_INPUT, "Admin UI")
        admin.annotate(id("@D.public.customers.email"), listOf("gdpr-personal"), "Primary contact", DataOrigin.API_IMPORT)
        admin.annotate(id("@D.public.customers.full_name"), listOf("gdpr-personal"))
        admin.annotate(id("@D.public.customers.birth_date"), listOf("gdpr-special"))
        admin.annotate(id("@D.public.customers.ssn"), listOf("gdpr-personal", "restricted"))
        admin.annotate(id("@D.public.orders.total"), listOf("confidential"), origin = DataOrigin.CALCULATED)
        admin.annotate(id("@D.public.orders.status"), origin = DataOrigin.MANUAL_INPUT)
        admin.annotate(id("@D.audit"), listOf("restricted"))
        val checkout = admin.postJson(
            "/api/v1/assets/${id("@D.public.orders")}/toadie-references",
            ToadieReferenceRequest(ToadieReferenceKind.USED_BY, "service", "checkout"),
        )
        check(checkout.status == HttpStatusCode.Created) { "the dense catalog's reference was refused: ${checkout.status}" }
    }

    private suspend fun linkAll(person: HttpClient) {
        person.link(
            LinkKind.REFERENCES,
            id("@D.audit.login_events.customer_id"),
            id("@D.public.customers.id"),
            note = "No constraint enforces it",
        )
        person.link(LinkKind.DERIVED_FROM, id("@W.dw.dim_customer.customer_id"), id("@D.public.customers.id"), LinkTransformation.COPY)
        person.link(LinkKind.DERIVED_FROM, id("@W.dw.dim_customer.email"), id("@D.public.customers.email"), LinkTransformation.TRANSFORMED)
        person.link(
            LinkKind.DERIVED_FROM,
            id("@W.dw.fact_orders.customer_id"),
            id("@W.dw.dim_customer.customer_id"),
            LinkTransformation.COPY,
        )
        person.link(LinkKind.DERIVED_FROM, id("@W.dw.fact_orders"), id("@D.public.orders"), LinkTransformation.AGGREGATED)
        person.link(LinkKind.DUPLICATES, id("@D.public.customers.email"), id("@D.audit.customers_copy.email"))
        person.link(LinkKind.DUPLICATES, id("@D.public.customers.id"), id("@D.audit.customers_copy.id"))
        person.link(LinkKind.DUPLICATES, id("@D.audit.customers_copy.email"), id("@D.audit.login_events.email"))
        person.link(LinkKind.DUPLICATES, id("@D.public.customers"), id("@D.audit.customers_copy"))
        person.link(LinkKind.REFERENCES, id("@W.dw.fact_orders"), id("@W.dw.dim_customer"))
    }
}
