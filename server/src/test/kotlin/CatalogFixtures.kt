package ch.nokillswit

import ch.nokillswit.catalog.AssetDetailResponse
import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetMetadataRequest
import ch.nokillswit.catalog.AssetPage
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.ClassificationList
import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.KeyKind
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkRequest
import ch.nokillswit.catalog.LinkResponse
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.TableType
import ch.nokillswit.connectors.ColumnSnapshot
import ch.nokillswit.connectors.KeySnapshot
import ch.nokillswit.connectors.ReferenceSnapshot
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableName
import ch.nokillswit.connectors.TableSnapshot
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import java.util.UUID
import kotlin.test.assertEquals

/*
 * Compact builders for the query and graph tests, whose catalogs are many and small. Importing and everything else over HTTP is in
 * `CatalogTestSupport.kt`.
 */

/** A catalogued database for a test: its name is unique, so a query scoped by it never sees another test's assets. */
fun uniqueDatabaseName(prefix: String = "qd"): String = prefix + UUID.randomUUID().toString().replace("-", "").take(10)

fun col(
    name: String,
    type: String,
    nullable: Boolean = true,
    comment: String? = null,
    default: String? = null,
    generated: Boolean = false,
    byteLength: Long? = null,
) = ColumnSnapshot(name, type, comment, nullable, default, generated, byteLength)

fun tbl(
    name: String,
    vararg columns: ColumnSnapshot,
    type: TableType = TableType.TABLE,
    comment: String? = null,
    rowEstimate: Long? = null,
    keys: List<KeySnapshot> = emptyList(),
    references: List<ReferenceSnapshot> = emptyList(),
    derivedFrom: List<TableName> = emptyList(),
) = TableSnapshot(name, type, comment, rowEstimate, columns.toList(), keys, references, derivedFrom)

fun schema(name: String, vararg tables: TableSnapshot, comment: String? = null) = SchemaSnapshot(name, comment, tables.toList())

fun key(kind: KeyKind, name: String, vararg columns: String) = KeySnapshot(kind, name, columns.toList())

fun fk(name: String, column: String, table: String, target: String, schema: String? = null) =
    ReferenceSnapshot(name, listOf(column), schema, table, listOf(target))

/** Every asset below [databaseId] in any state the list allows, by its path with the database name cut off ("public.orders.id"). */
suspend fun HttpClient.assetsBelow(databaseId: UInt): Map<String, AssetResponse> {
    val found = LinkedHashMap<String, AssetResponse>()
    for (kind in listOf(AssetKind.SCHEMA, AssetKind.TABLE, AssetKind.COLUMN)) {
        var page = 1
        do {
            val result: AssetPage = get("/api/v1/assets") {
                parameter("kind", kind.name)
                parameter("databaseId", databaseId)
                parameter("page", page)
                parameter("pageSize", 100)
            }.body()
            result.items.forEach { found[it.path.substringAfter('.')] = it }
            page++
        } while ((page - 1) * 100L < result.total)
    }
    return found
}

suspend fun HttpClient.classificationIds(): Map<String, UInt> =
    get("/api/v1/classifications").body<ClassificationList>().items.associate { it.key to it.id }

/** Replaces an asset's metadata as a whole, reading its revision first. */
suspend fun HttpClient.annotate(
    assetId: UInt,
    classifications: Collection<String> = emptyList(),
    description: String? = null,
    origin: DataOrigin? = null,
    originNote: String? = null,
) {
    val current = get("/api/v1/assets/$assetId").body<AssetDetailResponse>().asset
    val ids = classificationIds()
    val request = AssetMetadataRequest(
        description,
        origin,
        originNote,
        classifications.map { ids.getValue(it) },
        current.revision,
        current.owner?.id,
    )
    assertEquals(HttpStatusCode.NoContent, putJson("/api/v1/assets/$assetId/metadata", request).status)
}

suspend fun HttpClient.link(
    kind: LinkKind,
    source: UInt,
    target: UInt,
    transformation: LinkTransformation? = null,
    note: String? = null,
): UInt {
    val response = postJson("/api/v1/links", LinkRequest(kind, source, target, transformation, note))
    assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
    return response.body<LinkResponse>().id
}
