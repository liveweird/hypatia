package ch.nokillswit.connectors

import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.KeyKind
import ch.nokillswit.catalog.TableType
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.infra.fetch.DirectSocketFactory
import ch.nokillswit.infra.validation.JsonShapeVerdict
import ch.nokillswit.infra.validation.scanJsonShape
import java.io.IOException
import java.io.InterruptedIOException
import java.net.Proxy
import java.security.SecureRandom
import java.time.Duration
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Authenticator
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.BufferedSource

/**
 * ClickHouse over its HTTP interface. Reads `system.databases`, `system.tables` and `system.columns` with GET requests, which the
 * server itself runs read-only. A ClickHouse "database" is a schema here. ClickHouse shows an account only what it was granted.
 */
class ClickHouseConnector : SchemaConnector {
    override val engine = DatabaseEngine.CLICKHOUSE

    override fun test(target: ConnectionTarget): ServerFacts = connected(target) { session ->
        var version: String? = null
        session.query("SELECT version()") { version = it.text(0).capped(SchemaLimits.MAX_NAME) }
        ServerFacts(version ?: misread(), session.databases(target, ReadCounter()).map { it.name })
    }

    override fun read(target: ConnectionTarget): List<SchemaSnapshot> = connected(target) { session ->
        val counter = ReadCounter()
        val databases = session.databases(target, counter)
        val tables = session.tables(databases.mapTo(HashSet()) { it.name }, counter)
        session.columns(tables, counter)
        val readers = tables.values.flatMap { source -> source.readBy.map { reader -> reader to source.name } }
            .groupBy({ it.first }, { it.second })
        databases.map { database ->
            val own = tables.filterKeys { it.schema == database.name }
            SchemaSnapshot(
                database.name, database.comment,
                own.map { (name, parts) -> parts.toSnapshot(name.table, readers[name].orEmpty()) },
            ).also { it.externalId = database.externalId }
        }
    }

    private fun <T> connected(target: ConnectionTarget, block: (Session) -> T): T {
        // HTTP Basic puts the password in every request, whatever the mode: a server that may not have it is not asked anything at all.
        if (!target.mayHandOverPassword) throw ConnectorException(ConnectionProblem.PASSWORD_WITHHELD)
        requireConnectableHost(target.host)
        // Kept from one statement to the next, which follows at once: behind a load balancer another connection could lead to another
        // replica, and the columns of one server would be read into the tables of another.
        val pool = ConnectionPool()
        return try {
            block(Session(client(target, pool), target))
        } catch (e: IOException) {
            throw ConnectorException(e.connectionProblem(), cause = e)
        } catch (e: SerializationException) {
            throw ConnectorException(ConnectionProblem.FAILED, "The server did not answer like ClickHouse", e)
        } finally {
            pool.evictAll()
        }
    }

    /**
     * Sends every statement once. OkHttp repeats a `GET` by itself after some failed connections and after a `408`, which
     * `retryOnConnectionFailure(false)` stops, and after a `503` with `Retry-After: 0`, which only an answer without that header
     * does (as in `OperatorHttp`). The addresses of a host are still tried one after the other until one takes the connection; from
     * then on a connection that is lost fails the import.
     */
    private fun client(target: ConnectionTarget, pool: ConnectionPool): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .socketFactory(DirectSocketFactory)
            .connectionPool(pool)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .addNetworkInterceptor { chain -> chain.proceed(chain.request()).newBuilder().removeHeader("Retry-After").build() }
            .cookieJar(CookieJar.NO_COOKIES)
            .authenticator(Authenticator.NONE)
            .connectTimeout(CONNECT_TIMEOUT)
            .readTimeout(CALL_TIMEOUT)
            .callTimeout(CALL_TIMEOUT)
        when (target.tls) {
            TlsMode.REQUIRED -> {
                val unchecked = UncheckedCertificates()
                val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(unchecked), SecureRandom()) }
                builder.sslSocketFactory(context.socketFactory, unchecked).hostnameVerifier { _, _ -> true }
            }
            // The host name is asked for during the handshake, and OkHttp's own check of it, which stays, comes after.
            TlsMode.VERIFIED -> ServerTrust(target.trustedCertificates).let { builder.sslSocketFactory(it.socketFactory(), it.manager) }
            TlsMode.DISABLED -> Unit
        }
        return builder.build()
    }

    private companion object {
        val CONNECT_TIMEOUT: Duration = Duration.ofSeconds(10)
        val CALL_TIMEOUT: Duration = Duration.ofSeconds(60)
    }
}

/**
 * What a failure to reach the server comes to. A host with several addresses is tried address by address, and OkHttp throws the
 * last failure with the earlier ones suppressed: a certificate that was refused at the first, and a refused connection at the second,
 * is a certificate that was refused.
 */
internal fun IOException.connectionProblem(): ConnectionProblem {
    val certificate = certificateProblem()
    val related = related()
    return when {
        certificate != null -> certificate
        // OkHttp's own check of the host name, which comes after the handshake.
        related.any { it is SSLPeerUnverifiedException } -> ConnectionProblem.CERTIFICATE_OTHER_HOST
        related.any { it is SSLException } -> ConnectionProblem.TLS_FAILED
        this is InterruptedIOException -> ConnectionProblem.TIMED_OUT
        else -> ConnectionProblem.UNREACHABLE
    }
}

private const val MAX_RESPONSE_BYTES = 64L * 1024 * 1024
private const val MAX_ROW_BYTES = 1024L * 1024

/** Values in one row: a handful of columns, and two per view that reads the table. */
private const val MAX_ROW_VALUES = 20_000

/** A row is a list, and some of its columns are lists of texts. */
private const val MAX_ROW_DEPTH = 2
private const val HTTP_UNAUTHORIZED = 401
private const val HTTP_FORBIDDEN = 403

/** One set of credentials against one server; a row arrives as a JSON array of its columns. */
private class Session(private val client: OkHttpClient, private val target: ConnectionTarget) {
    /** Over all answers: the server on the other side decides how much it sends. */
    private var received = 0L

    /** Keeps no row: how many there are is up to the server, so what stays has to be counted by [onRow]. */
    fun query(sql: String, onRow: (JsonArray) -> Unit) {
        val url = HttpUrl.Builder()
            .scheme(if (target.tls == TlsMode.DISABLED) "http" else "https")
            .host(target.host)
            .port(target.port)
            .addQueryParameter("database", target.databaseName)
            .addQueryParameter("default_format", "JSONCompactEachRow")
            .addQueryParameter("query", sql)
            .build()
        val request = Request.Builder().url(url)
            // Encoded, so any character may stand in a name or password, and OkHttp keeps this header out of its messages.
            .header("Authorization", Credentials.basic(target.username, target.password, Charsets.UTF_8))
            // Otherwise OkHttp asks for gzip, and a small answer could unpack into one that fills the memory.
            .header("Accept-Encoding", "identity")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw ConnectorException(response.problem())
            val source = response.body.source()
            while (!source.exhausted()) {
                val line = source.row()
                if (line.isNotEmpty()) onRow(parsed(line))
            }
        }
    }

    /** The next line, never holding more of it than a row may have. */
    private fun BufferedSource.row(): ByteArray {
        val end = indexOf('\n'.code.toByte(), 0, MAX_ROW_BYTES)
        if (end == -1L && request(MAX_ROW_BYTES)) tooLarge()
        val length = if (end == -1L) buffer.size else end
        received += length + 1
        if (received > MAX_RESPONSE_BYTES) tooLarge()
        return readByteArray(length).also { if (end != -1L) skip(1) }
    }

    /** The values are counted before there is a tree of them: a million zeros are little to send and a lot to hold. */
    private fun parsed(line: ByteArray): JsonArray = when (scanJsonShape(line, MAX_ROW_DEPTH, MAX_ROW_VALUES)) {
        JsonShapeVerdict.Ok -> Json.parseToJsonElement(line.decodeToString()) as? JsonArray ?: misread()
        JsonShapeVerdict.TooDeep -> misread()
        else -> tooLarge()
    }

    private fun tooLarge(): Nothing = throw ConnectorException(ConnectionProblem.TOO_LARGE, "The answer is too large")

    private fun Response.problem(): ConnectionProblem = when (header("X-ClickHouse-Exception-Code")) {
        "516", "192", "193", "194" -> ConnectionProblem.AUTHENTICATION_FAILED
        "81" -> ConnectionProblem.DATABASE_NOT_FOUND
        "497" -> ConnectionProblem.PERMISSION_DENIED
        "159", "209" -> ConnectionProblem.TIMED_OUT
        else -> when (code) {
            HTTP_UNAUTHORIZED, HTTP_FORBIDDEN -> ConnectionProblem.AUTHENTICATION_FAILED
            else -> ConnectionProblem.FAILED
        }
    }
}

/** What answers is some other HTTP server, or a ClickHouse this code does not know. */
private fun misread(): Nothing = throw SerializationException("The answer is not the rows asked for")

private fun JsonArray.value(index: Int): JsonPrimitive = getOrNull(index) as? JsonPrimitive ?: misread()

private fun JsonArray.text(index: Int): String = value(index).content

private fun JsonArray.textOrNull(index: Int): String? = value(index).takeUnless { it is JsonNull }?.content?.takeIf { it.isNotBlank() }

private const val NO_UUID = "00000000-0000-0000-0000-000000000000"

/** The engine's identity of a database or table; those of an older kind have none. */
private fun JsonArray.uuidOrNull(index: Int): String? = textOrNull(index)?.takeIf { it != NO_UUID }

private fun JsonArray.flag(index: Int): Boolean = text(index).let { it == "1" || it == "true" }

private fun JsonArray.texts(index: Int): List<String> =
    (getOrNull(index) as? JsonArray ?: misread()).map { (it as? JsonPrimitive ?: misread()).content }

private val SYSTEM_DATABASES = setOf("system", "INFORMATION_SCHEMA", "information_schema")

private fun Session.databases(target: ConnectionTarget, counter: ReadCounter): List<SchemaSnapshot> = buildList {
    val wanted = target.schemas.toSet()
    query("SELECT name, comment, toString(uuid) FROM system.databases ORDER BY name") { row ->
        val name = row.text(0)
        if (name in SYSTEM_DATABASES || wanted.isNotEmpty() && name !in wanted) return@query
        counter.count("schemas", SchemaLimits.MAX_SCHEMAS)
        this += SchemaSnapshot(counter.name(name), counter.comment(row.textOrNull(1)))
            .also { it.externalId = row.uuidOrNull(2)?.let(counter::name) }
    }
}

private data class QualifiedName(val schema: String, val table: String)

private class ClickHouseTable(
    val name: TableName,
    val externalId: String?,
    val type: TableType,
    val comment: String?,
    val rowEstimate: Long?,
    val partitionKey: String?,
    val sortingKey: String?,
    /** The materialized views fed by this table. */
    val readBy: List<QualifiedName>,
) {
    val columns = ArrayList<ColumnSnapshot>()
    val primaryKey = ArrayList<String>()
    val sorting = ArrayList<String>()
    val partitioning = ArrayList<String>()

    fun toSnapshot(table: String, sources: List<TableName>): TableSnapshot =
        TableSnapshot(table, type, comment, rowEstimate, columns, keys(), emptyList(), sources).also { it.externalId = externalId }

    private fun keys(): List<KeySnapshot> = buildList {
        if (primaryKey.isNotEmpty()) add(KeySnapshot(KeyKind.PRIMARY_KEY, "PRIMARY KEY", primaryKey))
        sortingKey?.let { add(KeySnapshot(KeyKind.SORTING_KEY, "ORDER BY", sorting, it)) }
        partitionKey?.let { add(KeySnapshot(KeyKind.PARTITION_KEY, "PARTITION BY", partitioning, it)) }
    }
}

// Positions in the two SELECTs below, in order.
@Suppress("MagicNumber")
private fun Session.tables(schemas: Set<String>, counter: ReadCounter): Map<QualifiedName, ClickHouseTable> = buildMap {
    query(
        """SELECT database, name, toString(uuid), engine, comment, total_rows, partition_key, sorting_key,
                  dependencies_database, dependencies_table
             FROM system.tables WHERE NOT is_temporary ORDER BY database, name""",
    ) { row ->
        // `.inner…` is the hidden storage of a materialized view.
        if (row.text(0) !in schemas || row.text(1).startsWith(".inner")) return@query
        counter.count("tables", SchemaLimits.MAX_TABLES)
        val name = QualifiedName(counter.name(row.text(0)), counter.name(row.text(1)))
        put(
            name,
            ClickHouseTable(
                name = TableName(name.schema, name.table),
                externalId = row.uuidOrNull(2)?.let(counter::name),
                type = tableType(row.text(3)),
                comment = counter.comment(row.textOrNull(4)),
                rowEstimate = row.textOrNull(5)?.toLongOrNull(),
                partitionKey = counter.expression(row.textOrNull(6)),
                sortingKey = counter.expression(row.textOrNull(7)),
                readBy = row.texts(8).zip(row.texts(9)) { schema, view ->
                    counter.count("view dependencies", SchemaLimits.MAX_LINKS)
                    QualifiedName(counter.name(schema), counter.name(view))
                },
            ),
        )
    }
}

private fun tableType(engine: String): TableType = when {
    engine == "View" || engine == "LiveView" -> TableType.VIEW
    engine == "MaterializedView" -> TableType.MATERIALIZED_VIEW
    engine == "Dictionary" -> TableType.DICTIONARY
    engine.endsWith("MergeTree") || engine in setOf("Log", "TinyLog", "StripeLog", "Memory", "Distributed", "Buffer") -> TableType.TABLE
    else -> TableType.FOREIGN_TABLE
}

private val COMPUTED_KINDS = setOf("MATERIALIZED", "ALIAS")

@Suppress("MagicNumber")
private fun Session.columns(tables: Map<QualifiedName, ClickHouseTable>, counter: ReadCounter) {
    query(
        """SELECT database, table, name, type, default_kind, default_expression, comment,
                  is_in_primary_key, is_in_sorting_key, is_in_partition_key
             FROM system.columns ORDER BY database, table, position""",
    ) { row ->
        val table = tables[QualifiedName(row.text(0), row.text(1))] ?: return@query
        counter.count("columns", SchemaLimits.MAX_COLUMNS)
        val name = counter.name(row.text(2))
        val type = row.text(3)
        table.columns += ColumnSnapshot(
            name = name,
            dataType = counter.type(type),
            comment = counter.comment(row.textOrNull(6)),
            nullable = isNullableClickHouseType(type),
            defaultExpression = counter.expression(row.textOrNull(5)),
            generated = row.text(4) in COMPUTED_KINDS,
        ).also {
            val facts = clickHouseTypeFacts(type)
            it.facts = facts.copy(allowedValues = counter.allowedValues(facts.allowedValues))
        }
        if (row.flag(7)) table.primaryKey += name
        if (row.flag(8)) table.sorting += name
        if (row.flag(9)) table.partitioning += name
    }
}
