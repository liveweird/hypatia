package ch.nokillswit

import ch.nokillswit.catalog.AssetDetailResponse
import ch.nokillswit.catalog.AssetPage
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkList
import ch.nokillswit.catalog.LinkRequest
import ch.nokillswit.catalog.LinkResponse
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.textOrNull
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import java.util.UUID
import kotlin.test.assertEquals
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/** What the tests of a damaged row (`DamagedRowTest`, `DamagedRowWritesTest`) share: two databases of one shape, one of them to damage. */

internal fun schemaOf(tag: String) = SchemaSnapshot(
    "public",
    null,
    listOf(
        TableSnapshot(
            "customers_$tag",
            columns = listOf(columnOf("id", "integer", nullable = false), columnOf("email", "text")),
            keys = listOf(pkOf("customers_$tag", "id")),
        ),
        TableSnapshot(
            "orders_$tag",
            columns = listOf(
                columnOf("id", "bigint", nullable = false),
                columnOf("customer_id", "integer"),
                columnOf("amount_$tag", "numeric"),
            ),
            keys = listOf(pkOf("orders_$tag", "id")),
            references = listOf(fkOf("orders_customer_fk", "customer_id", "customers_$tag")),
        ),
    ),
)

/**
 * Two databases of the same shape, [good] and [bad], whose names and assets carry [tag] so that a search finds them alone, and a
 * lineage link from the column `amount_<tag>` of [bad] to the one of [good], which has the other end in the database that gets damaged.
 */
internal class Shops(
    val client: HttpClient,
    val tag: String,
    val good: DatabaseResponse,
    val bad: DatabaseResponse,
    val goodAmount: AssetResponse,
    val badAmount: AssetResponse,
    val badOrders: AssetResponse,
    val across: LinkResponse,
)

internal suspend fun ApplicationTestBuilder.shops(): Shops {
    val tag = UUID.randomUUID().toString().take(8)
    val client = catalogAdmin()
    val good = client.addDatabase("dmg-ok-$tag")
    val bad = client.addDatabase("dmg-bad-$tag")
    client.importSchemas(good.id, schemaOf(tag))
    client.importSchemas(bad.id, schemaOf(tag))
    val goodAmount = client.assetAt(good.id, "${good.name}.public.orders_$tag.amount_$tag")
    val badAmount = client.assetAt(bad.id, "${bad.name}.public.orders_$tag.amount_$tag")
    val badOrders = client.assetAt(bad.id, "${bad.name}.public.orders_$tag")
    val request = LinkRequest(LinkKind.DERIVED_FROM, badAmount.id, goodAmount.id, LinkTransformation.COPY)
    val linked = client.postJson("/api/v1/links", request)
    assertEquals(HttpStatusCode.Created, linked.status, linked.bodyAsText())
    val across = client.ok(linked.headers["Location"]!!).body<LinkResponse>()
    return Shops(client, tag, good, bad, goodAmount, badAmount, badOrders, across)
}

internal suspend fun Shops.drop() {
    for (id in listOf(good.id, bad.id)) client.delete("/api/v1/databases/$id")
}

internal suspend fun damage(table: String, set: String, id: UInt) = suspendTransaction(sharedDatabaseForTests()) {
    SqlText("UPDATE $table SET $set WHERE id = ").bind(id).execute()
}

internal suspend fun stored(table: String, column: String, id: UInt): String? = suspendTransaction(sharedDatabaseForTests()) {
    SqlText("SELECT $column AS v FROM $table WHERE id = ").bind(id).rows { it.textOrNull("v") }.singleOrNull()
}

internal suspend fun HttpClient.ok(path: String): HttpResponse =
    get(path).also { assertEquals(HttpStatusCode.OK, it.status, "$path: ${it.bodyAsText().take(300)}") }

internal suspend fun HttpClient.detail(id: UInt): AssetDetailResponse = ok("/api/v1/assets/$id").body()

internal suspend fun HttpClient.assets(kind: String, tag: String, page: Int = 1, pageSize: Int = 100): AssetPage =
    ok("/api/v1/assets?kind=$kind&q=$tag&page=$page&pageSize=$pageSize").body()

internal suspend fun HttpClient.linksOf(id: UInt): LinkList = ok("/api/v1/assets/$id/links").body()

/** The table `orders_<tag>` of the healthy database of [s]. */
internal suspend fun HttpClient.orders(s: Shops): AssetResponse =
    assets("TABLE", s.tag).items.single { it.databaseId == s.good.id && it.name.startsWith("orders_") }
