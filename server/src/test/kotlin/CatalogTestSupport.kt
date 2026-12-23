package ch.nokillswit

import ch.nokillswit.catalog.AssetDetailResponse
import ch.nokillswit.catalog.AssetEventResponse
import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetMetadataRequest
import ch.nokillswit.catalog.AssetPage
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.AssetState
import ch.nokillswit.catalog.ClassificationCategory
import ch.nokillswit.catalog.ClassificationRequest
import ch.nokillswit.catalog.ClassificationResponse
import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.DatabaseConnectionRequest
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.DatabaseRequest
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.KeyKind
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkRequest
import ch.nokillswit.catalog.LinkResponse
import ch.nokillswit.catalog.OwnerRequest
import ch.nokillswit.catalog.OwnerResponse
import ch.nokillswit.catalog.TableType
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ColumnSnapshot
import ch.nokillswit.connectors.KeySnapshot
import ch.nokillswit.connectors.ReferenceSnapshot
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableName
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.sync.ConnectionTestResponse
import ch.nokillswit.sync.SchemaDocumentRequest
import ch.nokillswit.sync.SyncRequest
import ch.nokillswit.sync.SyncRunResponse
import ch.nokillswit.sync.SyncStatus
import ch.nokillswit.sync.SyncRunDetail
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import kotlin.test.assertEquals

/*
 * Fixtures of the catalog tests. Every database and classification a test mints has a unique name: the PostgreSQL container is
 * shared by the whole suite, so nothing may assert absolute counts of shared state.
 */

fun freshName(prefix: String): String = "$prefix-${UUID.randomUUID().toString().take(8)}"

suspend fun ApplicationTestBuilder.catalogAdminAndId(): Pair<HttpClient, UInt> {
    val email = uniqueEmail("catalog-admin")
    val id = TestUsers.seed(email = email, password = "pw", role = UserRole.ADMIN)
    return authedClient(email, "pw") to id
}

suspend fun ApplicationTestBuilder.catalogAdmin(): HttpClient = catalogAdminAndId().first

suspend fun ApplicationTestBuilder.catalogUser(): HttpClient = seededClient("catalog-user")

suspend fun HttpClient.addDatabase(
    name: String = freshName("db"),
    engine: DatabaseEngine = DatabaseEngine.POSTGRESQL,
    connection: DatabaseConnectionRequest? = null,
): DatabaseResponse {
    val response = postJson("/api/v1/databases", DatabaseRequest(name, engine, connection))
    assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
    return response.body()
}

suspend fun HttpClient.importDoc(databaseId: UInt, document: SchemaDocumentRequest): SyncRunDetail {
    val response = postJson("/api/v1/databases/$databaseId/schema-document", document)
    assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
    return response.body()
}

suspend fun HttpClient.importSchemas(databaseId: UInt, vararg schemas: SchemaSnapshot, complete: Boolean = false): SyncRunDetail =
    importDoc(databaseId, SchemaDocumentRequest(complete = complete, schemas = schemas.toList()))

/** A run that claims to be working on [databaseId], as an import cut off by a crash would leave it. */
suspend fun insertRunningRun(databaseId: UInt, startedBy: UInt, startedAt: Long = System.currentTimeMillis()): UInt =
    suspendTransaction(sharedDatabaseForTests()) {
        SqlText("INSERT INTO sync_runs (database_id, source, status, started_by, started_at) VALUES (").bind(databaseId)
            .sql(", 'DOCUMENT', 'RUNNING', ").bind(startedBy).sql(", ").bind(startedAt).sql(") RETURNING id")
            .rows { it.id("id") }.single()
    }

suspend fun HttpClient.connectionTest(databaseId: UInt): ConnectionTestResponse {
    val response = post("/api/v1/databases/$databaseId/connection-test")
    assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
    return response.body()
}

/** Starts an import over the stored connection and waits for its run to end. */
suspend fun HttpClient.importOverConnection(databaseId: UInt, preview: Boolean = false): SyncRunDetail {
    val started = postJson("/api/v1/databases/$databaseId/sync-runs", SyncRequest(preview))
    assertEquals(HttpStatusCode.Accepted, started.status, started.bodyAsText())
    val run = started.body<SyncRunResponse>()
    assertEquals("/api/v1/databases/$databaseId/sync-runs/${run.id}", started.headers[HttpHeaders.Location])
    return awaitRun(databaseId, run.id)
}

suspend fun HttpClient.awaitRun(databaseId: UInt, runId: UInt): SyncRunDetail = withTimeout(60_000) {
    var detail: SyncRunDetail
    do {
        val response = get("/api/v1/databases/$databaseId/sync-runs/$runId")
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        detail = response.body()
        if (detail.run.status == SyncStatus.RUNNING) delay(50)
    } while (detail.run.status == SyncStatus.RUNNING)
    detail
}

/** A database with the [shopSchema] imported. */
suspend fun HttpClient.shopDatabase(name: String = freshName("shop")): DatabaseResponse {
    val created = addDatabase(name)
    importSchemas(created.id, shopSchema())
    return created
}

/** Every asset of [databaseId] in [state], by its path (`shop.public.orders.total`). A fixture stays under 100 per kind. */
suspend fun HttpClient.assetsByPath(databaseId: UInt, state: AssetState = AssetState.ACTIVE): Map<String, AssetResponse> =
    AssetKind.entries.flatMap { kind ->
        val response = get("/api/v1/assets?kind=$kind&databaseId=$databaseId&state=$state&pageSize=100")
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        response.body<AssetPage>().items
    }.associateBy { it.path }

suspend fun HttpClient.assetAt(databaseId: UInt, path: String, state: AssetState = AssetState.ACTIVE): AssetResponse =
    checkNotNull(assetsByPath(databaseId, state)[path]) { "no asset $path in $state" }

suspend fun HttpClient.assetDetail(id: UInt): AssetDetailResponse {
    val response = get("/api/v1/assets/$id")
    assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
    return response.body()
}

suspend fun HttpClient.assetEvents(id: UInt): List<AssetEventResponse> {
    val response = get("/api/v1/assets/$id/events?pageSize=100")
    assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
    return response.body<PageResponse<AssetEventResponse>>().items
}

/** Replaces the metadata of [asset] with exactly what is given, against the revision the asset has now. */
suspend fun HttpClient.annotateAsset(
    asset: AssetResponse,
    description: String? = null,
    origin: DataOrigin? = null,
    originNote: String? = null,
    classificationIds: List<UInt> = emptyList(),
) {
    val current = assetDetail(asset.id).asset
    val response = putJson(
        "/api/v1/assets/${asset.id}/metadata",
        AssetMetadataRequest(description, origin, originNote, classificationIds, current.revision, current.owner?.id),
    )
    assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())
}

suspend fun HttpClient.createOwner(key: String = freshName("own"), contact: String? = "$key@example.test"): OwnerResponse {
    val response = postJson("/api/v1/owners", OwnerRequest(key, "Name of $key", contact, null))
    assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
    return response.body()
}

/** Gives [asset] the owner [ownerId] (none for null) and keeps the rest of its metadata, against the revision it has now. */
suspend fun HttpClient.putOwner(asset: UInt, ownerId: UInt?, revision: Long? = null): HttpResponse {
    val current = assetDetail(asset).asset
    val request = AssetMetadataRequest(
        current.description,
        current.origin,
        current.originNote,
        current.classifications.map { it.id },
        revision ?: current.revision,
        ownerId,
    )
    return putJson("/api/v1/assets/$asset/metadata", request)
}

suspend fun HttpClient.setOwner(asset: UInt, ownerId: UInt?) {
    val response = putOwner(asset, ownerId)
    assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())
}

private const val CLASSIFICATION_BUDGET = 60
private const val CLASSIFICATION_MIN_AGE_NANOS = 60_000_000_000L
private val mintedClassifications = java.util.concurrent.ConcurrentLinkedQueue<Pair<UInt, Long>>()

/**
 * The registry holds at most 100 classifications and every test of the JVM shares it. When the active ones near the budget,
 * those earlier tests minted are retired, with whatever still carries them.
 */
private suspend fun retireOldClassifications() {
    val old = mintedClassifications.filter { System.nanoTime() - it.second > CLASSIFICATION_MIN_AGE_NANOS }.map { it.first }
    if (old.isEmpty()) return
    suspendTransaction(sharedDatabaseForTests()) {
        val active = SqlText("SELECT count(*) FROM classifications WHERE NOT marked_as_deleted").long()
        if (active < CLASSIFICATION_BUDGET) return@suspendTransaction
        SqlText("DELETE FROM asset_classifications WHERE classification_id = ").bindAnyId(old).execute()
        SqlText("UPDATE classifications SET marked_as_deleted = TRUE WHERE id = ").bindAnyId(old).execute()
        mintedClassifications.removeIf { it.first in old }
    }
}

suspend fun HttpClient.addClassification(
    key: String = freshName("cls"),
    category: ClassificationCategory = ClassificationCategory.OTHER,
    position: Int = 0,
): ClassificationResponse {
    retireOldClassifications()
    val response = postJson(
        "/api/v1/classifications",
        ClassificationRequest(key = key, name = "Name of $key", category = category, color = "blue", position = position),
    )
    assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
    return response.body<ClassificationResponse>().also { mintedClassifications.add(it.id to System.nanoTime()) }
}

suspend fun HttpClient.addLink(kind: LinkKind, source: UInt, target: UInt): LinkResponse {
    val response = postJson("/api/v1/links", LinkRequest(kind, source, target))
    assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
    return response.body()
}

fun connectionTo(
    host: String,
    port: Int,
    databaseName: String,
    username: String,
    password: String?,
    tls: TlsMode = TlsMode.DISABLED,
    passwordToUnverifiedServer: Boolean = false,
) = DatabaseConnectionRequest(host, port, databaseName, username, password, tls, passwordToUnverifiedServer = passwordToUnverifiedServer)

fun columnOf(
    name: String,
    dataType: String,
    nullable: Boolean = true,
    comment: String? = null,
    defaultExpression: String? = null,
    generated: Boolean = false,
    allowedValues: List<String>? = null,
) = ColumnSnapshot(name, dataType, comment, nullable, defaultExpression, generated, allowedValues = allowedValues)

fun pkOf(table: String, vararg columns: String) = KeySnapshot(KeyKind.PRIMARY_KEY, "${table}_pkey", columns.toList())

fun fkOf(name: String, column: String, targetTable: String, targetColumn: String = "id", targetSchema: String? = null) =
    ReferenceSnapshot(name, listOf(column), targetSchema, targetTable, listOf(targetColumn))

val CUSTOMERS_TABLE = TableSnapshot(
    name = "customers",
    comment = "People who buy",
    rowEstimate = 1_000,
    columns = listOf(
        columnOf("id", "integer", nullable = false),
        columnOf("email", "character varying(200)"),
        columnOf("name", "text"),
    ),
    keys = listOf(pkOf("customers", "id"), KeySnapshot(KeyKind.UNIQUE, "customers_email_key", listOf("email"))),
)

val ORDERS_TABLE = TableSnapshot(
    name = "orders",
    columns = listOf(
        columnOf("id", "bigint", nullable = false),
        columnOf("customer_id", "integer", nullable = false),
        columnOf("total", "numeric(10,2)"),
    ),
    keys = listOf(pkOf("orders", "id")),
    references = listOf(fkOf("orders_customer_fk", "customer_id", "customers")),
)

val ORDER_TOTALS_VIEW = TableSnapshot(
    name = "order_totals",
    type = TableType.VIEW,
    columns = listOf(columnOf("customer_id", "integer"), columnOf("total", "numeric")),
    derivedFrom = listOf(TableName(null, "orders")),
)

/** Two tables, a foreign key between them and a view on one: 3 tables and 8 columns, 2 links. */
fun shopSchema(name: String = "public") = SchemaSnapshot(name, "Main schema", listOf(CUSTOMERS_TABLE, ORDERS_TABLE, ORDER_TOTALS_VIEW))
