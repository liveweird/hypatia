package ch.nokillswit

import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What a query answers, end to end over HTTP, against the dense catalog (`DenseCatalog.kt`, which draws the whole picture).
 * Every case is a query and the exact set of assets it must return; each is scoped by the unique database names `@D` and `@W`.
 */
class QuerySemanticsTest {

    private val customers = "@D.public.customers"
    private val orders = "@D.public.orders"
    private val items = "@D.public.order_items"
    private val products = "@D.public.products"
    private val emails = "@D.public.customer_emails"
    private val logins = "@D.audit.login_events"
    private val copy = "@D.audit.customers_copy"
    private val dim = "@W.dw.dim_customer"
    private val facts = "@W.dw.fact_orders"

    private suspend fun ApplicationTestBuilder.catalog(): Pair<HttpClient, DenseCatalog> {
        val client = seededClient("query", UserRole.ADMIN)
        return client to DenseCatalog.ensure(client)
    }

    private fun cols(table: String, vararg names: String) = names.map { "$table.$it" }

    private val everyEmailOfD = listOf("$customers.email", "$emails.email", "$logins.email", "$copy.email")

    @Test
    fun `containment finds what holds what, from either end`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        client.assertQueries(
            catalog,
            mapOf(
                "MATCH (t:Table)-[:HAS]->(c:Column) WHERE t.database = '@D' AND c.name = 'email' RETURN t" to
                    listOf(customers, emails, logins, copy),
                "MATCH (t:Table)-[:HAS]->(c:Column) WHERE t.database = '@D' AND c.name = 'email' RETURN c" to everyEmailOfD,
                "MATCH (t:Table)-[:HAS]->(c:Column) WHERE t.database = '@D' AND c.name = 'email' RETURN t, c" to
                    listOf(customers, emails, logins, copy) + everyEmailOfD,
                "MATCH (t:Table)-[:HAS]->(c:Column) WHERE t.database = '@D' AND c.name = 'email' RETURN *" to
                    listOf(customers, emails, logins, copy) + everyEmailOfD,
                "MATCH (s:Schema)-[:HAS]->(t:Table {name: 'customers'}) WHERE s.database = '@D' RETURN s" to listOf("@D.public"),
                "MATCH (d:Database {name: '@D'})-[:HAS]->(s:Schema) RETURN s" to listOf("@D.public", "@D.audit", "@D.empty"),
                "MATCH (a)-[:HAS]->(c:Column) WHERE c.database = '@W' RETURN a" to listOf(dim, facts),
                "MATCH (c:Column)<-[:HAS]-(t:Table {name: 'customers', database: '@D'}) RETURN c" to
                    cols(customers, "id", "email", "full_name", "birth_date", "ssn", "created_at"),
                "MATCH (t:Table {name: 'customers', database: '@D'})-[:HAS]-(x) RETURN x" to
                    listOf("@D.public") + cols(customers, "id", "email", "full_name", "birth_date", "ssn", "created_at"),
                "MATCH (s:Schema {name: 'public', database: '@D'})-[:HAS]-(x:Database|Table) RETURN x" to
                    listOf("@D", customers, orders, items, products, emails),
            ),
        )
    }

    @Test
    fun `HAS with a range reaches over levels, and zero means the asset itself`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        client.assertQueries(
            catalog,
            mapOf(
                "MATCH (d:Database {name: '@D'})-[:HAS*]->(x) WHERE x.name = 'id' RETURN x" to
                    cols(customers, "id") + cols(orders, "id") + cols(products, "id") + cols(emails, "id") + cols(logins, "id") +
                    cols(copy, "id"),
                "MATCH (d:Database {name: '@D'})-[:HAS*1..2]->(x) WHERE x.name = 'customers' RETURN x" to listOf(customers),
                "MATCH (d:Database {name: '@D'})-[:HAS*]->(c:Column) WHERE c.name = 'email' RETURN c" to everyEmailOfD,
                "MATCH (s:Schema {name: 'audit', database: '@D'})-[:HAS*2]->(c:Column) RETURN c" to
                    cols(logins, "id", "customer_id", "email", "at") + cols(copy, "id", "email"),
                "MATCH (t:Table {name: 'customers', database: '@D'})-[:HAS*0..1]->(x) RETURN x" to
                    listOf(customers) + cols(customers, "id", "email", "full_name", "birth_date", "ssn", "created_at"),
                "MATCH (d:Database {name: '@W'})-[:HAS*]->(x) RETURN x" to
                    listOf("@W.dw", dim, facts) + cols(dim, "customer_id", "email", "full_name") + cols(facts, "order_id", "customer_id"),
                "MATCH (c:Column {name: 'sku'})<-[:HAS*]-(x) WHERE c.database = '@D' RETURN x" to
                    listOf("@D", "@D.public", products),
            ),
        )
    }

    @Test
    fun `labels may be alternatives, and a node without one is any kind`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        client.assertQueries(
            catalog,
            mapOf(
                "MATCH (x:Schema|Table) WHERE x.database = '@D' AND x.name IN ['public', 'orders', 'empty'] RETURN x" to
                    listOf("@D.public", orders, "@D.empty"),
                "MATCH (d:Database) WHERE d.name IN ['@D', '@W'] RETURN d" to listOf("@D", "@W"),
                "MATCH (x) WHERE x.name = '@D' RETURN x" to listOf("@D"),
                "MATCH (x:Table|Column) WHERE x.database = '@D' AND x.byteLength < 8 RETURN x" to
                    cols(customers, "birth_date") + cols(items, "product_id", "qty") + cols(products, "id"),
                "MATCH (x:table|COLUMN) WHERE x.database = '@D' AND x.name = 'sku' RETURN x" to cols(products, "sku"),
            ),
        )
    }

    @Test
    fun `property maps compare with equality, whatever the type`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        client.assertQueries(
            catalog,
            mapOf(
                "MATCH (t:Table {tableType: 'VIEW', database: '@D'}) RETURN t" to listOf(emails),
                "MATCH (c:Column {primaryKey: true, database: '@D'}) RETURN c" to
                    listOf("$customers.id", "$orders.id", "$items.order_id", "$items.product_id", "$products.id"),
                "MATCH (c:Column {name: 'id', byteLength: 8, database: '@D'}) RETURN c" to
                    cols(customers, "id") + cols(orders, "id") + cols(emails, "id") + cols(logins, "id") + cols(copy, "id"),
                "MATCH (c:Column {default: 'now()', database: '@D'}) RETURN c" to cols(customers, "created_at"),
                "MATCH (c:Column {default: \"'new'::character varying\", database: '@D'}) RETURN c" to cols(orders, "status"),
                "MATCH (c:Column {generated: true, database: '@D'}) RETURN c" to cols(orders, "total"),
                "MATCH (t:Table {rowEstimate: 1000, database: '@D'}) RETURN t" to listOf(customers),
                "MATCH (t:Table {rowEstimate: 120000.0, database: '@D'}) RETURN t" to listOf(items),
                "MATCH (s:Schema {comment: 'Nothing here', database: '@D'}) RETURN s" to listOf("@D.empty"),
                "MATCH (t:Table {origin: 'MANUAL_INPUT', originNote: 'Admin UI', database: '@D'}) RETURN t" to listOf(customers),
                "MATCH (c:Column {typeName: 'character varying', database: '@D'}) RETURN c" to
                    everyEmailOfD + cols(orders, "status"),
                "MATCH (c:Column {charLength: 255, database: '@D'}) RETURN c" to everyEmailOfD,
                "MATCH (c:Column {scale: 2, database: '@D'}) RETURN c" to
                    listOf("$orders.total", "$items.unit_price", "$products.price"),
                "MATCH (c:Column {precision: 12}) WHERE c.database = '@D' RETURN c" to listOf("$orders.total"),
                "MATCH (c:Column {engine: 'MYSQL'}) RETURN c".replace("RETURN c", "WHERE c.database = '@W' RETURN c") to
                    cols(dim, "customer_id", "email", "full_name") + cols(facts, "order_id", "customer_id"),
            ),
        )
    }

    @Test
    fun `every comparison operator, on numbers, text and each other`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val ordersOnly = "c.database = '@D' AND c.table = 'orders'"
        client.assertQueries(
            catalog,
            mapOf(
                "MATCH (c:Column) WHERE c.database = '@D' AND c.table = 'customers' AND c.name <> 'id' AND c.name != 'email' RETURN c" to
                    cols(customers, "full_name", "birth_date", "ssn", "created_at"),
                "MATCH (c:Column) WHERE $ordersOnly AND c.byteLength < 16 RETURN c" to cols(orders, "id", "customer_id", "placed_at"),
                "MATCH (c:Column) WHERE $ordersOnly AND c.byteLength <= 16 RETURN c" to
                    cols(orders, "id", "customer_id", "placed_at", "total"),
                "MATCH (c:Column) WHERE $ordersOnly AND c.byteLength > 16 RETURN c" to cols(orders, "status"),
                "MATCH (c:Column) WHERE $ordersOnly AND c.byteLength >= 80 RETURN c" to cols(orders, "status"),
                "MATCH (c:Column) WHERE $ordersOnly AND c.byteLength = 16 RETURN c" to cols(orders, "total"),
                "MATCH (c:Column) WHERE $ordersOnly AND c.position >= 4 RETURN c" to cols(orders, "note", "placed_at"),
                "MATCH (c:Column) WHERE $ordersOnly AND c.position < 1 RETURN c" to cols(orders, "id"),
                "MATCH (c:Column) WHERE $ordersOnly AND c.position > -1 RETURN c" to
                    cols(orders, "id", "customer_id", "total", "status", "note", "placed_at"),
                "MATCH (c:Column) WHERE c.database = '@D' AND c.table = 'order_items' AND c.byteLength < 8.5 RETURN c" to
                    cols(items, "order_id", "product_id", "qty"),
                "MATCH (c:Column) WHERE 8 > c.byteLength AND c.table = 'order_items' AND c.database = '@D' RETURN c" to
                    cols(items, "product_id", "qty"),
                "MATCH (c:Column) WHERE c.database = '@D' AND c.byteLength > c.charLength RETURN c" to
                    cols(customers, "email", "full_name", "ssn") + cols(orders, "status") + cols(products, "sku", "title") +
                    cols(emails, "email") + cols(logins, "email") + cols(copy, "email"),
                "MATCH (t:Table) WHERE t.database = '@D' AND t.rowEstimate > 1000 RETURN t" to listOf(orders, items),
                "MATCH (t:Table) WHERE t.database = '@D' AND t.columnCount >= 6 RETURN t" to listOf(customers, orders),
                "MATCH (s:Schema) WHERE s.database = '@D' AND s.tableCount = 0 RETURN s" to listOf("@D.empty"),
                "MATCH (d:Database) WHERE d.name = '@D' AND d.schemaCount = 3 RETURN d" to listOf("@D"),
                "MATCH (d:Database) WHERE d.name = '@D' AND d.engine = 'POSTGRESQL' RETURN d" to listOf("@D"),
            ),
        )
    }

    @Test
    fun `text operators are case sensitive and match what they say`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val endingInId = listOf("$orders.customer_id", "$items.order_id", "$items.product_id", "$logins.customer_id")
        val idColumns = cols(customers, "id") + cols(orders, "id") + cols(products, "id") + cols(emails, "id") + cols(logins, "id") +
            cols(copy, "id")
        client.assertQueries(
            catalog,
            mapOf(
                "MATCH (c:Column) WHERE c.database = '@D' AND c.name CONTAINS 'mail' RETURN c" to everyEmailOfD,
                "MATCH (c:Column) WHERE c.database = '@D' AND c.name CONTAINS 'MAIL' RETURN c" to emptyList(),
                "MATCH (c:Column) WHERE c.database = '@D' AND c.name STARTS WITH 'customer' RETURN c" to
                    listOf("$orders.customer_id", "$logins.customer_id"),
                "MATCH (c:Column) WHERE c.database = '@D' AND c.name ENDS WITH '_id' RETURN c" to endingInId,
                "MATCH (c:Column) WHERE c.database = '@D' AND c.name =~ '.*_id' RETURN c" to endingInId,
                "MATCH (c:Column) WHERE c.database = '@D' AND c.name =~ 'id' RETURN c" to idColumns,
                "MATCH (c:Column) WHERE c.database = '@D' AND c.name =~ '(?i).*MAIL.*' RETURN c" to everyEmailOfD,
                "MATCH (c:Column) WHERE c.database = '@D' AND c.name =~ '.*MAIL.*' RETURN c" to emptyList(),
                "MATCH (c:Column) WHERE c.database = '@D' AND c.name =~ 'id|sku' RETURN c" to idColumns + cols(products, "sku"),
                "MATCH (c:Column) WHERE c.database = '@D' AND c.name =~ '[a-z]+_at' RETURN c" to
                    cols(customers, "created_at") + cols(orders, "placed_at"),
                "MATCH (c:Column) WHERE c.database = '@D' AND c.name =~ 'ema' RETURN c" to emptyList(),
                "MATCH (c:Column) WHERE c.database = '@D' AND c.name CONTAINS '' AND c.table = 'products' RETURN c" to
                    cols(products, "id", "sku", "title", "price"),
                "MATCH (c:Column) WHERE c.database = '@D' AND c.name ENDS WITH '' AND c.table = 'products' RETURN c" to
                    cols(products, "id", "sku", "title", "price"),
                "MATCH (c:Column) WHERE c.database = '@D' AND c.name IN ['sku', 'title'] RETURN c" to cols(products, "sku", "title"),
                "MATCH (c:Column) WHERE c.database = '@D' AND c.byteLength IN [2, 4] RETURN c" to
                    listOf("$items.qty", "$customers.birth_date", "$items.product_id", "$products.id"),
                "MATCH (c:Column) WHERE c.database = '@D' AND c.name IN [] RETURN c" to emptyList(),
            ),
        )
    }

    @Test
    fun `NULL is neither true nor false, so a comparison never selects it, even under NOT`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val ordersOnly = "c.database = '@D' AND c.table = 'orders'"
        client.assertQueries(
            catalog,
            mapOf(
                "MATCH (c:Column) WHERE c.database = '@D' AND c.byteLength IS NULL RETURN c" to cols(orders, "note"),
                "MATCH (c:Column) WHERE $ordersOnly AND c.byteLength IS NOT NULL RETURN c" to
                    cols(orders, "id", "customer_id", "total", "status", "placed_at"),
                "MATCH (c:Column) WHERE $ordersOnly AND c.byteLength < 8 RETURN c" to emptyList(),
                "MATCH (c:Column) WHERE $ordersOnly AND NOT c.byteLength >= 8 RETURN c" to emptyList(),
                "MATCH (c:Column) WHERE $ordersOnly AND NOT (c.byteLength >= 8 OR c.byteLength IS NULL) RETURN c" to emptyList(),
                "MATCH (c:Column) WHERE $ordersOnly AND (c.byteLength >= 80 OR c.byteLength IS NULL) RETURN c" to
                    cols(orders, "status", "note"),
                "MATCH (c:Column) WHERE c.database = '@D' AND c.comment IS NOT NULL RETURN c" to cols(orders, "note"),
                "MATCH (c:Column) WHERE c.database = '@D' AND c.comment <> 'x' RETURN c" to cols(orders, "note"),
                "MATCH (c:Column) WHERE c.database = '@D' AND NOT c.comment = 'x' RETURN c" to cols(orders, "note"),
                "MATCH (c:Column) WHERE c.database = '@D' AND c.description IS NOT NULL RETURN c" to
                    listOf("$customers.email", "$orders.note"),
                "MATCH (t:Table) WHERE t.database = '@D' AND t.description IS NULL RETURN t" to listOf(
                    items,
                    products,
                    emails,
                    logins,
                    copy,
                ),
                "MATCH (t:Table) WHERE t.database = '@D' AND t.description IS NOT NULL RETURN t" to listOf(customers, orders),
                "MATCH (t:Table) WHERE t.database = '@D' AND t.comment = 'People who buy' RETURN t" to listOf(customers),
                "MATCH (t:Table) WHERE t.database = '@D' AND t.description = 'Customer master data' RETURN t" to listOf(customers),
                "MATCH (x:Table|Column) WHERE x.database = '@D' AND x.table = 'customers' AND x.byteLength IS NULL RETURN x" to
                    emptyList(),
                "MATCH (x:Table|Column) WHERE x.database = '@D' AND x.name = 'customers' AND x.byteLength IS NULL RETURN x" to
                    listOf(customers),
            ),
        )
    }

    @Test
    fun `a property of one kind is NULL on every other kind, whatever its row holds`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        client.assertQueries(
            catalog,
            mapOf(
                "MATCH (x:Table|Column) WHERE x.database = '@D' AND x.name = 'customers' AND x.generated IS NULL RETURN x" to
                    listOf(customers),
                "MATCH (x:Table|Column) WHERE x.database = '@D' AND x.name = 'customers' AND NOT x.primaryKey RETURN x" to emptyList(),
                "MATCH (x:Table|Column) WHERE x.database = '@D' AND x.name = 'customers' AND x.position IS NOT NULL RETURN x" to
                    emptyList(),
                "MATCH (x:Table|Column) WHERE x.database = '@D' AND x.table = 'customers' AND x.columnCount IS NOT NULL RETURN x" to
                    emptyList(),
            ),
        )
    }

    @Test
    fun `flags, NOT, AND and OR combine by their precedence`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val primaryKeys = listOf("$customers.id", "$orders.id", "$items.order_id", "$items.product_id", "$products.id")
        client.assertQueries(
            catalog,
            mapOf(
                "MATCH (c:Column) WHERE c.database = '@D' AND c.primaryKey RETURN c" to primaryKeys,
                "MATCH (c:Column) WHERE c.database = '@D' AND c.unique RETURN c" to listOf("$customers.email", "$products.sku"),
                "MATCH (c:Column) WHERE c.database = '@D' AND c.foreignKey RETURN c" to
                    listOf("$orders.customer_id", "$items.order_id", "$items.product_id"),
                "MATCH (c:Column) WHERE c.database = '@D' AND c.indexed RETURN c" to
                    primaryKeys + listOf("$customers.email", "$products.sku", "$orders.placed_at"),
                "MATCH (c:Column) WHERE c.database = '@D' AND c.generated RETURN c" to listOf("$orders.total"),
                "MATCH (c:Column) WHERE c.database = '@D' AND NOT c.nullable RETURN c" to
                    listOf("$customers.id", "$orders.id", "$orders.customer_id", "$items.order_id", "$items.product_id", "$products.id"),
                "MATCH (c:Column) WHERE c.database = '@D' AND c.table = 'products' AND c.name = 'sku' OR c.name = 'ssn' " +
                    "AND c.database = '@D' RETURN c" to listOf("$products.sku", "$customers.ssn"),
                "MATCH (c:Column) WHERE c.database = '@D' AND (c.name = 'sku' OR c.name = 'ssn') RETURN c" to
                    listOf("$products.sku", "$customers.ssn"),
                "MATCH (c:Column) WHERE c.database = '@D' AND NOT (c.name = 'sku' OR c.name = 'ssn') AND c.table = 'products' RETURN c" to
                    cols(products, "id", "title", "price"),
                "MATCH (c:Column) WHERE c.database = '@D' AND c.primaryKey AND NOT NOT c.unique RETURN c" to emptyList(),
                "MATCH (c:Column) WHERE c.database = '@D' AND (c.primaryKey OR c.unique) AND c.table = 'products' RETURN c" to
                    listOf("$products.id", "$products.sku"),
                "MATCH (c:Column) WHERE c.database = '@D' AND c.origin = 'MANUAL_INPUT' RETURN c" to listOf("$orders.status"),
                "MATCH (c:Column) WHERE c.database = '@D' AND c.origin IN ['API_IMPORT', 'CALCULATED'] RETURN c" to
                    listOf("$customers.email", "$orders.total"),
                "MATCH (t:Table) WHERE t.database = '@D' AND t.origin = 'MANUAL_INPUT' AND t.originNote = 'Admin UI' RETURN t" to
                    listOf(customers),
            ),
        )
    }

    @Test
    fun `classifications are a list of own, inherited and column ones, asked by key or by text`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val customerColumns = cols(customers, "id", "email", "full_name", "birth_date", "ssn", "created_at")
        val auditColumns = cols(logins, "id", "customer_id", "email", "at") + cols(copy, "id", "email")
        client.assertQueries(
            catalog,
            mapOf(
                "MATCH (c:Column) WHERE c.database = '@D' AND 'gdpr-personal' IN c.classifications RETURN c" to
                    cols(customers, "email", "full_name", "ssn"),
                "MATCH (c:Column) WHERE c.database = '@D' AND 'internal' IN c.classifications RETURN c" to customerColumns,
                "MATCH (c:Column) WHERE c.database = '@D' AND 'restricted' IN c.classifications RETURN c" to
                    cols(customers, "ssn") + auditColumns,
                "MATCH (c:Column) WHERE c.database = '@D' AND 'restricted' IN c.ownClassifications RETURN c" to cols(customers, "ssn"),
                "MATCH (c:Column) WHERE c.database = '@D' AND 'internal' IN c.ownClassifications RETURN c" to emptyList(),
                "MATCH (t:Table) WHERE t.database = '@D' AND 'internal' IN t.ownClassifications RETURN t" to listOf(customers),
                "MATCH (c:Column) WHERE c.database = '@D' AND c.classifications STARTS WITH 'gdpr' RETURN c" to
                    cols(customers, "email", "full_name", "birth_date", "ssn"),
                "MATCH (c:Column) WHERE c.database = '@D' AND c.classifications ENDS WITH 'special' RETURN c" to cols(
                    customers,
                    "birth_date",
                ),
                "MATCH (c:Column) WHERE c.database = '@D' AND c.classifications CONTAINS 'dpr-p' RETURN c" to
                    cols(customers, "email", "full_name", "ssn"),
                "MATCH (c:Column) WHERE c.database = '@D' AND c.classifications =~ 'gdpr-.*' RETURN c" to
                    cols(customers, "email", "full_name", "birth_date", "ssn"),
                "MATCH (c:Column) WHERE c.database = '@D' AND c.classifications =~ '(?i)GDPR-SPECIAL' RETURN c" to
                    cols(customers, "birth_date"),
                "MATCH (t:Table) WHERE t.database = '@D' AND t.classifications CONTAINS 'gdpr' RETURN t" to listOf(customers),
                "MATCH (t:Table) WHERE t.database = '@D' AND 'confidential' IN t.classifications RETURN t" to listOf(orders),
                "MATCH (t:Table) WHERE t.database = '@D' AND t.classifications IS NULL RETURN t" to listOf(items, products, emails),
                "MATCH (t:Table) WHERE t.database = '@D' AND t.classifications IS NOT NULL RETURN t" to
                    listOf(customers, orders, logins, copy),
                "MATCH (c:Column) WHERE c.database = '@D' AND c.classifications IS NULL RETURN c" to
                    cols(
                        orders,
                        "id",
                        "customer_id",
                        "status",
                        "note",
                        "placed_at",
                    ) + cols(items, "order_id", "product_id", "qty", "unit_price") +
                    cols(products, "id", "sku", "title", "price") + cols(emails, "email", "id"),
                "MATCH (c:Column) WHERE c.database = '@D' AND c.table = 'orders' AND NOT 'confidential' IN c.classifications RETURN c" to
                    cols(orders, "id", "customer_id", "status", "note", "placed_at"),
                "MATCH (s:Schema) WHERE s.database = '@D' AND 'restricted' IN s.classifications RETURN s" to listOf("@D.audit"),
                "MATCH (s:Schema) WHERE s.database = '@D' AND s.classifications IS NULL RETURN s" to listOf("@D.public", "@D.empty"),
            ),
        )
    }

    @Test
    fun `tables related to a table through one kind of relationship, in either direction`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        client.assertQueries(
            catalog,
            mapOf(
                "MATCH (t:Table)-[:REFERENCES]->(target:Table {name: 'customers'}) WHERE target.database = '@D' RETURN t" to
                    listOf(orders, logins),
                "MATCH (target:Table {name: 'customers', database: '@D'})<-[:REFERENCES]-(t:Table) RETURN t" to listOf(orders, logins),
                "MATCH (t:Table)-[:REFERENCES]->(target:Table {name: 'customers'}) WHERE target.database = '@D' RETURN t, target" to
                    listOf(orders, logins, customers),
                "MATCH (a:Table {name: 'orders', database: '@D'})-[:REFERENCES]-(b:Table) RETURN b" to listOf(customers, items),
                "MATCH (a:Table {database: '@D'})-[:REFERENCES]->(b:Table {database: '@D'}) RETURN a, b" to
                    listOf(orders, logins, items, customers, products),
                "MATCH (v:Table)-[:DERIVED_FROM]->(src:Table) WHERE src.database = '@D' RETURN v" to listOf(emails, facts, dim),
                "MATCH (v:Table)-[:DERIVED_FROM]->(src:Table) WHERE src.database = '@D' RETURN src" to listOf(customers, orders),
                "MATCH (a:Table {database: '@D'})-[:DUPLICATES]-(b:Table) RETURN a" to listOf(customers, copy, logins),
                "MATCH (a:Table {database: '@D'})-[:DUPLICATES]->(b:Table) RETURN b" to listOf(customers, copy, logins),
                "MATCH (a:Table {database: '@D'})<-[:DUPLICATES]-(b:Table) RETURN b" to listOf(customers, copy, logins),
                "MATCH (a:Table {name: 'customers', database: '@D'})-[:DUPLICATES]-(b:Table) RETURN b" to listOf(copy),
                "MATCH (a:Table {database: '@W'})-[:REFERENCES]->(b:Table) RETURN b" to listOf(dim),
            ),
        )
    }

    @Test
    fun `column links, with the column or its table at either end`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        client.assertQueries(
            catalog,
            mapOf(
                "MATCH (c:Column)-[:REFERENCES]->(p:Column) WHERE c.database = '@D' AND p.database = '@D' RETURN c" to
                    listOf("$orders.customer_id", "$items.order_id", "$items.product_id", "$logins.customer_id"),
                "MATCH (c:Column)-[:REFERENCES]->(p:Column) WHERE c.database = '@D' AND p.database = '@D' RETURN p" to
                    listOf("$customers.id", "$orders.id", "$products.id"),
                "MATCH (t:Table)-[:REFERENCES]->(c:Column {name: 'id'}) WHERE t.database = '@D' RETURN t" to listOf(orders, items, logins),
                "MATCH (c:Column {name: 'id'})<-[:REFERENCES]-(t:Table) WHERE t.database = '@D' RETURN c" to
                    listOf("$customers.id", "$orders.id", "$products.id"),
                "MATCH (a:Column)-[:DERIVED_FROM]->(b:Column) WHERE b.database = '@D' RETURN a" to
                    listOf("$dim.customer_id", "$dim.email"),
                "MATCH (b:Column)<-[:DERIVED_FROM]-(a:Column) WHERE b.database = '@D' RETURN b" to
                    listOf("$customers.id", "$customers.email"),
                "MATCH (a:Column {name: 'email', database: '@D'})-[:DUPLICATES]-(b:Column) RETURN b" to
                    listOf("$customers.email", "$copy.email", "$logins.email"),
                "MATCH (a:Column {name: 'email', database: '@D'})-[:DUPLICATES]->(b:Column) RETURN a" to
                    listOf("$customers.email", "$copy.email", "$logins.email"),
                "MATCH (a:Column {table: 'customers', database: '@D'})-[:DUPLICATES]-(b:Column) RETURN b" to
                    listOf("$copy.email", "$copy.id"),
                "MATCH (a:Column)-[:REFERENCES|DERIVED_FROM]->(b:Column {name: 'id', table: 'customers', database: '@D'}) RETURN a" to
                    listOf("$orders.customer_id", "$logins.customer_id", "$dim.customer_id"),
                "MATCH (a:Column)-[:REFERENCES|DUPLICATES]-(b:Column {name: 'id', table: 'customers', database: '@D'}) RETURN a" to
                    listOf("$orders.customer_id", "$logins.customer_id", "$copy.id"),
                "MATCH (a:Column)-[:DUPLICATES|duplicates]-(b:Column {name: 'id', table: 'customers', database: '@D'}) RETURN a" to
                    listOf("$copy.id"),
            ),
        )
    }

    @Test
    fun `a relationship variable reads the link's own properties`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val references = "MATCH (c:Column)-[r:REFERENCES]->(p:Column) WHERE c.database = '@D' AND"
        val derived = "MATCH (a:Column)-[r:DERIVED_FROM]->(b:Column) WHERE a.database IN ['@D', '@W'] AND"
        client.assertQueries(
            catalog,
            mapOf(
                "$references r.provenance = 'DATABASE' RETURN c" to listOf("$orders.customer_id", "$items.order_id", "$items.product_id"),
                "$references r.provenance = 'USER' RETURN c" to listOf("$logins.customer_id"),
                "$references r.provenance = 'AGENT' RETURN c" to emptyList(),
                "$references r.name = 'fk_orders_customer' RETURN c" to listOf("$orders.customer_id"),
                "$references r.name IS NULL RETURN c" to listOf("$logins.customer_id"),
                "$references r.name STARTS WITH 'fk_items' RETURN c" to listOf("$items.order_id", "$items.product_id"),
                "$references r.note CONTAINS 'constraint' RETURN c" to listOf("$logins.customer_id"),
                "$references r.note IS NULL RETURN c" to listOf("$orders.customer_id", "$items.order_id", "$items.product_id"),
                "$derived r.transformation = 'COPY' RETURN a" to listOf("$dim.customer_id", "$facts.customer_id"),
                "$derived r.transformation = 'TRANSFORMED' RETURN a" to listOf("$dim.email"),
                "$derived r.transformation IN ['COPY', 'TRANSFORMED'] AND b.database = '@D' RETURN a" to
                    listOf("$dim.customer_id", "$dim.email"),
            ),
        )
    }

    @Test
    fun `a relationship of any length follows links up to its bound`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val customerId = "{name: 'id', table: 'customers', database: '@D'}"
        client.assertQueries(
            catalog,
            mapOf(
                "MATCH (c:Column)-[:DERIVED_FROM*]->(s:Column $customerId) RETURN c" to listOf("$dim.customer_id", "$facts.customer_id"),
                "MATCH (s:Column $customerId)<-[:DERIVED_FROM*]-(c:Column) RETURN c" to listOf("$dim.customer_id", "$facts.customer_id"),
                "MATCH (c:Column)-[:DERIVED_FROM*1]->(s:Column $customerId) RETURN c" to listOf("$dim.customer_id"),
                "MATCH (c:Column)-[:DERIVED_FROM*..1]->(s:Column $customerId) RETURN c" to listOf("$dim.customer_id"),
                "MATCH (c:Column)-[:DERIVED_FROM*2]->(s:Column $customerId) RETURN c" to listOf("$facts.customer_id"),
                "MATCH (c:Column)-[:DERIVED_FROM*2..]->(s:Column $customerId) RETURN c" to listOf("$facts.customer_id"),
                "MATCH (c:Column)-[:DERIVED_FROM*3..]->(s:Column $customerId) RETURN c" to emptyList(),
                "MATCH (c:Column)-[:DERIVED_FROM*0..1]->(s:Column $customerId) RETURN c" to listOf("$customers.id", "$dim.customer_id"),
                "MATCH (c:Column)-[:DERIVED_FROM*]->(s:Column {name: 'customer_id', table: 'dim_customer', database: '@W'}) RETURN c" to
                    listOf("$facts.customer_id"),
                "MATCH (c:Column)-[:DERIVED_FROM*]->(s:Column $customerId) RETURN s" to listOf("$customers.id"),
                "MATCH (c:Column)-[:DERIVED_FROM*0..]->(s:Column {name: 'customer_id', database: '@W'}) RETURN c" to
                    listOf("$dim.customer_id", "$facts.customer_id"),
                "MATCH (t:Table)-[:DERIVED_FROM*]->(s:Table {name: 'customers', database: '@D'}) RETURN t" to listOf(emails, dim, facts),
                "MATCH (t:Table)-[:DERIVED_FROM*2]->(s:Table {name: 'customers', database: '@D'}) RETURN t" to listOf(facts),
                "MATCH (a:Column {name: 'email', table: 'customers', database: '@D'})-[:DUPLICATES*..1]-(b:Column) RETURN b" to
                    listOf("$copy.email"),
                "MATCH (a:Column {name: 'email', table: 'customers', database: '@D'})-[:DUPLICATES*2]-(b:Column) RETURN b" to
                    listOf("$logins.email", "$customers.email"),
                "MATCH (a:Column {name: 'email', table: 'customers', database: '@D'})-[:REFERENCES|DUPLICATES*3]-(b:Column) RETURN b" to
                    listOf("$copy.email"),
                // Several kinds without a direction, round a cycle: customers.id is its own neighbour's neighbour.
                "MATCH (a:Column $customerId)-[:DERIVED_FROM|DUPLICATES*]-(b:Column) RETURN b" to
                    listOf("$customers.id", "$dim.customer_id", "$copy.id", "$facts.customer_id"),
                "MATCH (a:Column $customerId)-[:DERIVED_FROM|DUPLICATES*2]-(b:Column) RETURN b" to
                    listOf("$customers.id", "$facts.customer_id"),
                // Against the arrow, DUPLICATES is still read both ways and the other kind only from its target to its source.
                "MATCH (a:Column $customerId)<-[:REFERENCES|DUPLICATES*]-(b:Column) RETURN b" to
                    listOf("$logins.customer_id", "$orders.customer_id", "$copy.id", "$customers.id"),
                "MATCH (a:Column $customerId)-[:REFERENCES|DUPLICATES*]->(b:Column) RETURN b" to
                    listOf("$copy.id", "$customers.id"),
            ),
        )
    }

    @Test
    fun `several patterns, several MATCH clauses and chains that mix containment and links`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        client.assertQueries(
            catalog,
            mapOf(
                "MATCH (o:Table {name: 'orders', database: " +
                    "'@D'})-[:HAS]->(c:Column)-[:REFERENCES]->(p:Column)<-[:HAS]-(t:Table) RETURN t" to
                    listOf(customers),
                "MATCH (t:Table {name: 'orders', database: '@D'}) MATCH (t)-[:REFERENCES]->(u:Table) RETURN u" to listOf(customers),
                "MATCH (t:Table)-[:REFERENCES]->(u:Table) MATCH (u)-[:HAS]->(c:Column {name: 'email'}) WHERE t.database = '@D' RETURN t" to
                    listOf(orders, logins),
                "MATCH (a:Table) WHERE a.database = '@D' MATCH (a)-[:HAS]->(c:Column) WHERE c.name = 'sku' RETURN a" to listOf(products),
                "MATCH (a:Table {database: '@D'})-[:HAS]->(c:Column {name: 'sku'}), (a)-[:HAS]->(d:Column {name: 'title'}) RETURN a, d" to
                    listOf(products, "$products.title"),
                "MATCH (a:Table {database: '@D'}), (b:Table {database: '@D'}) WHERE a.name = b.name AND b.schema = 'audit' RETURN a" to
                    listOf(copy, logins),
                "MATCH (a:Column), (b:Column) WHERE a.name = b.name AND a.database = '@D' AND b.database = '@W' RETURN a" to
                    listOf("$orders.customer_id", "$logins.customer_id", "$items.order_id", "$customers.full_name") + everyEmailOfD,
                "MATCH (a:Column), (b:Column) WHERE a.name = b.name AND a.database = '@D' AND b.database = '@W' RETURN b" to
                    listOf("$dim.customer_id", "$dim.email", "$dim.full_name", "$facts.order_id", "$facts.customer_id"),
                "MATCH (t:Table), (c:Column) WHERE t.name = c.table AND t.database = '@D' AND " +
                    "c.database = '@D' AND c.name = 'sku' RETURN t" to
                    listOf(products),
                "MATCH (a:Column), (b:Column) WHERE a.table = b.table AND a.database = '@D' AND b.database = '@D' AND " +
                    "a.name = 'sku' AND b.name = 'title' RETURN a, b" to listOf("$products.sku", "$products.title"),
                "MATCH (a:Column), (b:Column) WHERE a.name = b.name AND a.schema = b.schema AND a.dataType <> b.dataType " +
                    "AND a.database = '@D' AND b.database = '@D' RETURN a" to
                    listOf("$customers.id", "$orders.id", "$products.id", "$emails.id"),
            ),
        )
    }

    @Test
    fun `EXISTS asks about a pattern around a row, NOT EXISTS about its absence`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        client.assertQueries(
            catalog,
            mapOf(
                "MATCH (t:Table) WHERE t.database = '@D' AND NOT EXISTS { (t)-[:HAS]->(c:Column) WHERE c.primaryKey } RETURN t" to
                    listOf(emails, logins, copy),
                "MATCH (t:Table) WHERE t.database = '@D' AND EXISTS { (t)-[:HAS]->(c:Column) WHERE c.primaryKey } RETURN t" to
                    listOf(customers, orders, items, products),
                "MATCH (t:Table) WHERE t.database = '@D' AND EXISTS { MATCH (t)-[:HAS]->(:Column)-[:REFERENCES]->(:Column) } RETURN t" to
                    listOf(orders, items, logins),
                "MATCH (t:Table) WHERE t.database = '@D' AND NOT EXISTS { (t)<-[:REFERENCES]-(:Table) } RETURN t" to
                    listOf(items, emails, logins, copy),
                "MATCH (s:Schema) WHERE s.database = '@D' AND EXISTS { (s)-[:HAS]->(t:Table) WHERE EXISTS " +
                    "{ (t)-[:HAS]->(c:Column) WHERE c.byteLength > 1000 } } RETURN s" to listOf("@D.public", "@D.audit"),
                "MATCH (s:Schema) WHERE s.database = '@D' AND NOT EXISTS { (s)-[:HAS]->(:Table) } RETURN s" to listOf("@D.empty"),
                "MATCH (s:Schema) WHERE s.database = '@D' AND EXISTS { (s)-[:HAS]->(t:Table) WHERE EXISTS " +
                    "{ (t)-[:HAS]->(c:Column) WHERE c.schema = s.name AND c.name = 'sku' } } RETURN s" to listOf("@D.public"),
                "MATCH (t:Table) WHERE t.database = '@D' AND EXISTS { (t)-[:HAS]->(a:Column), (t)-[:HAS]->(b:Column) " +
                    "WHERE a.name = 'email' AND b.name = 'id' } RETURN t" to listOf(customers, emails, logins, copy),
                "MATCH (t:Table) WHERE t.database = '@D' AND (t.name = 'products' OR " +
                    "EXISTS { (t)<-[:REFERENCES]-(:Table {name: 'login_events'}) }) RETURN t" to listOf(products, customers),
                "MATCH (t:Table) WHERE t.database = '@D' AND EXISTS { (c:Column) WHERE c.table = t.name AND c.database = t.database " +
                    "AND c.name = 'sku' } RETURN t" to listOf(products),
                "MATCH (c:Column) WHERE c.database = '@D' AND EXISTS { " +
                    "(c)-[r:REFERENCES]->(:Column) WHERE r.provenance = 'USER' } RETURN c" to
                    listOf("$logins.customer_id"),
                "MATCH (c:Column) WHERE c.database = '@D' AND c.name = 'email' AND NOT EXISTS { (c)-[:DUPLICATES]-(:Column) } RETURN c" to
                    listOf("$emails.email"),
                "MATCH (c:Column) WHERE c.database = '@W' AND EXISTS { (c)-[:DERIVED_FROM*2]->(:Column) } RETURN c" to
                    listOf("$facts.customer_id"),
                "MATCH (t:Table) WHERE t.database = '@D' AND EXISTS { (t)-[:HAS]->(c:Column {name: 'email'}) } " +
                    "AND NOT EXISTS { (t)-[:HAS]->(k:Column {primaryKey: true}) } AND t.tableType = 'TABLE' RETURN t" to listOf(
                        logins,
                        copy,
                    ),
                "MATCH (t:Table {database: '@D'}) WHERE EXISTS { (t)-[:HAS]->(c:Column) WHERE c.name = 'email' AND " +
                    "EXISTS { (c)-[:DUPLICATES]-(d:Column) WHERE d.table = 'login_events' } } RETURN t" to listOf(copy),
            ),
        )
    }

    @Test
    fun `removed assets, and links that touch them, are not there`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        client.assertQueries(
            catalog,
            mapOf(
                "MATCH (t:Table {name: 'legacy_orders'}) WHERE t.database = '@D' RETURN t" to emptyList(),
                "MATCH (c:Column {database: '@D'}) WHERE c.table = 'legacy_orders' RETURN c" to emptyList(),
                "MATCH (t:Table)-[:REFERENCES]->(target:Table {name: 'customers', database: '@D'}) RETURN t" to listOf(orders, logins),
                "MATCH (c:Column)-[:REFERENCES]->(p:Column {name: 'id', table: 'customers', database: '@D'}) RETURN c" to
                    listOf("$orders.customer_id", "$logins.customer_id"),
            ),
        )
    }

    @Test
    fun `a walk does not lead through a removed column`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.addDatabase()
        fun public(vararg tables: String) =
            SchemaSnapshot("public", tables = tables.map { TableSnapshot(it, columns = listOf(columnOf("x", "text"))) })
        admin.importSchemas(db.id, public("first", "middle", "last", "beside"))
        suspend fun x(table: String) = admin.assetAt(db.id, "${db.name}.public.$table.x").id
        for (kind in listOf(LinkKind.DERIVED_FROM, LinkKind.DUPLICATES)) {
            admin.addLink(kind, x("first"), x("middle"))
            admin.addLink(kind, x("middle"), x("last"))
        }
        admin.addLink(LinkKind.DERIVED_FROM, x("first"), x("beside"))
        suspend fun reached(walk: String) =
            admin.queryPage("MATCH (a:Column {table: 'first', database: '${db.name}'})$walk(b:Column) RETURN b").items
                .map { it.path.split(".")[2] }.toSet()
        val walks = listOf("DERIVED_FROM*]->", "DERIVED_FROM*]-", "DERIVED_FROM|DUPLICATES*]-", "DERIVED_FROM*2]->", "DUPLICATES*]-")
            .map { "-[:$it" }
        val start = setOf("first")
        val before = walks.map { reached(it) - start }
        val all = setOf("middle", "last", "beside")
        assertEquals(listOf(all, all, all, setOf("last"), setOf("middle", "last")), before)

        admin.importSchemas(db.id, public("first", "last", "beside"), complete = true)

        assertEquals(listOf(setOf("beside"), setOf("beside"), setOf("beside"), setOf(), setOf()), walks.map { reached(it) - start })
    }

    @Test
    fun `a query can name an asset by its number`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val id = catalog.id("$customers.email")
        client.assertQueries(catalog, mapOf("MATCH (c:Column) WHERE c.id = $id RETURN c" to listOf("$customers.email")))
    }
}
