package ch.nokillswit

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate

/** What the next answers of a [ClickHouseStub] do instead of answering from its tables. */
sealed interface StubFault {
    /** An error status, with ClickHouse's own code in its header when [exceptionCode] is given, and `Retry-After` when [retryAfter] is. */
    class Fails(val status: Int, val exceptionCode: Int? = null, val retryAfter: String? = null) : StubFault

    /** A statement with [part] in it is read and the connection closed without an answer; every other one is answered. */
    class Drops(val part: String) : StubFault

    /** A redirect to [location], before the stub looks at who asks. */
    class Redirects(val location: String) : StubFault

    /** An answer that is not rows. */
    class Garbage(val body: String) : StubFault

    /** One row of [length] characters, without the line break that would end it when not [ended]. */
    class OneRow(val length: Int, val ended: Boolean) : StubFault

    /** [lines] rows of [lineLength] characters each. */
    class Huge(val lines: Int, val lineLength: Int) : StubFault

    /**
     * Answers properly, but only once [release] has opened: every statement waits for it, and [held] counts the statements
     * that have arrived and waited, cumulatively (it never goes down when they are released), so a test can hold the reader of an
     * import for as long as it needs and know that it is held.
     */
    class Holds(val release: CountDownLatch) : StubFault {
        val held = AtomicInteger()
    }
}

private fun row(vararg cells: Any?): JsonArray = JsonArray(
    cells.map {
        when (it) {
            null -> JsonNull
            is Collection<*> -> JsonArray(it.map { item -> JsonPrimitive(item.toString()) })
            is Number -> JsonPrimitive(it)
            else -> JsonPrimitive(it.toString())
        }
    },
)

/**
 * A ClickHouse's HTTP interface as far as the connector uses it: it answers the connector's `SELECT`s on `system.*` with the
 * fixed tables of a small `shop` database and records every statement it was sent. Plain HTTP, or HTTPS with a self-signed
 * certificate when [secure].
 */
class ClickHouseStub(
    private val user: String = "reader",
    private val password: String = "ch-secret",
    secure: Boolean = false,
    /** What a secure stub shows: for 127.0.0.1 and nobody's but its own, unless a test says a JVM trusts it. */
    val certificate: HeldCertificate = HeldCertificate.Builder().commonName("127.0.0.1").addSubjectAlternativeName("127.0.0.1").build(),
) : AutoCloseable {
    val queries = CopyOnWriteArrayList<String>()
    val databasesSeen = CopyOnWriteArrayList<String>()
    val encodingsAsked = CopyOnWriteArrayList<String>()

    /** The client's port of every statement: the same one for statements that came on one connection. */
    val clientPorts = CopyOnWriteArrayList<Int>()

    @Volatile
    var fault: StubFault? = null

    private val workers = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
    private val server: HttpServer = if (secure) {
        HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            httpsConfigurator = HttpsConfigurator(HandshakeCertificates.Builder().heldCertificate(certificate).build().sslContext())
        }
    } else {
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    }.apply {
        executor = workers
        createContext("/") { handle(it) }
        start()
    }

    val port: Int get() = server.address.port

    override fun close() {
        server.stop(0)
        workers.shutdownNow()
    }

    private fun handle(exchange: HttpExchange) {
        exchange.use {
            val parameters = it.requestURI.rawQuery.orEmpty().split('&').filter { part -> part.isNotEmpty() }.associate { part ->
                val (name, value) = part.split('=', limit = 2).let { pieces -> pieces[0] to pieces.getOrElse(1) { "" } }
                URLDecoder.decode(name, Charsets.UTF_8) to URLDecoder.decode(value, Charsets.UTF_8)
            }
            val sql = parameters["query"].orEmpty()
            queries += sql
            clientPorts += it.remoteAddress.port
            databasesSeen += parameters["database"].orEmpty()
            encodingsAsked += it.requestHeaders.getFirst("Accept-Encoding")
            val authenticated = it.requestHeaders.getFirst("Authorization") ==
                "Basic " + Base64.getEncoder().encodeToString("$user:$password".toByteArray())
            val planned = fault
            when {
                it.requestMethod != "GET" -> respond(it, 405, "GET only")
                planned is StubFault.Fails -> {
                    planned.exceptionCode?.let { code -> it.responseHeaders.add("X-ClickHouse-Exception-Code", code.toString()) }
                    planned.retryAfter?.let { seconds -> it.responseHeaders.add("Retry-After", seconds) }
                    respond(it, planned.status, "Code: ${planned.exceptionCode}. DB::Exception: with the password $password in it")
                }
                planned is StubFault.Redirects -> {
                    it.responseHeaders.add("Location", planned.location)
                    respond(it, 302, "")
                }
                !authenticated -> {
                    it.responseHeaders.add("X-ClickHouse-Exception-Code", "516")
                    respond(it, 403, "Code: 516. DB::Exception: $user: Authentication failed: password is incorrect")
                }
                // Closed by `use`, with nothing sent.
                planned is StubFault.Drops && planned.part in sql -> Unit
                planned is StubFault.Garbage -> respond(it, 200, planned.body)
                planned is StubFault.OneRow -> respond(it, 200, "[\"${"x".repeat(planned.length)}\"]" + if (planned.ended) "\n" else "")
                planned is StubFault.Huge -> {
                    it.sendResponseHeaders(200, 0)
                    it.responseBody.bufferedWriter().use { out ->
                        repeat(planned.lines) { index -> out.write("[\"d$index\",\"${"x".repeat(planned.lineLength)}\",\"$NO_UUID\"]\n") }
                    }
                }
                planned is StubFault.Holds -> {
                    planned.held.incrementAndGet()
                    // An outer bound so that a test that never releases fails and does not hang the suite.
                    check(planned.release.await(HOLD_LIMIT_SECONDS, TimeUnit.SECONDS)) { "a held statement was never released" }
                    answer(it, sql)
                }
                else -> answer(it, sql)
            }
        }
    }

    private fun answer(exchange: HttpExchange, sql: String) {
        val rows = when {
            sql.startsWith("SELECT version()") -> listOf(row("24.8.4.13"))
            "FROM system.databases" in sql -> DATABASES
            "FROM system.tables" in sql -> TABLES
            "FROM system.columns" in sql -> COLUMNS
            else -> return respond(exchange, 400, "unknown statement")
        }
        respond(exchange, 200, rows.joinToString("") { it.toString() + "\n" })
    }

    private fun respond(exchange: HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray()
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    companion object {
        private const val HOLD_LIMIT_SECONDS = 60L

        const val EVENTS_UUID = "11111111-1111-1111-1111-111111111111"
        const val NO_UUID = "00000000-0000-0000-0000-000000000000"

        const val SHOP_UUID = "99999999-9999-9999-9999-999999999999"

        private val DATABASES = listOf(
            row("INFORMATION_SCHEMA", "", NO_UUID),
            row("information_schema", "", NO_UUID),
            row("logs", "", NO_UUID),
            row("shop", "The shop", SHOP_UUID),
            row("system", "", NO_UUID),
        )

        // database, name, uuid, engine, comment, total_rows, partition_key, sorting_key, dependencies_database, dependencies_table
        private val TABLES = listOf(
            row("logs", "access", NO_UUID, "Log", "", null, "", "", emptyList<String>(), emptyList<String>()),
            row(
                "shop",
                ".inner.events_daily",
                "22222222-2222-2222-2222-222222222222",
                "MergeTree",
                "",
                "5",
                "",
                "day",
                emptyList<String>(),
                emptyList<String>(),
            ),
            row("shop", "dict", NO_UUID, "Dictionary", "", null, "", "", emptyList<String>(), emptyList<String>()),
            row(
                "shop",
                "events",
                EVENTS_UUID,
                "MergeTree",
                "What happened",
                "1200",
                "toYYYYMM(day)",
                "id, day",
                listOf("shop"),
                listOf("events_daily"),
            ),
            row(
                "shop",
                "events_daily",
                "33333333-3333-3333-3333-333333333333",
                "MaterializedView",
                "",
                null,
                "",
                "",
                emptyList<String>(),
                emptyList<String>(),
            ),
            row("shop", "mem", NO_UUID, "Memory", "", "3", "", "", emptyList<String>(), emptyList<String>()),
            row("shop", "remote", NO_UUID, "PostgreSQL", "", null, "", "", emptyList<String>(), emptyList<String>()),
            row("shop", "v_users", NO_UUID, "View", "", null, "", "", emptyList<String>(), emptyList<String>()),
            row("system", "tables", NO_UUID, "SystemTables", "", null, "", "", emptyList<String>(), emptyList<String>()),
        )

        // database, table, name, type, default_kind, default_expression, comment, in primary key, in sorting key, in partition key
        private val COLUMNS = listOf(
            row("logs", "access", "line", "String", "", "", "", 0, 0, 0),
            row("shop", ".inner.events_daily", "day", "Date", "", "", "", 0, 1, 0),
            row("shop", "dict", "key", "UInt64", "", "", "", 0, 0, 0),
            row("shop", "events", "id", "UInt64", "", "", "Row id", 1, 1, 0),
            row("shop", "events", "day", "Date", "", "", "", 0, 1, 1),
            row("shop", "events", "payload", "Nullable(String)", "", "", "", 0, 0, 0),
            row("shop", "events", "tags", "Array(LowCardinality(String))", "", "", "", 0, 0, 0),
            row("shop", "events", "price", "Decimal(18, 4)", "DEFAULT", "0", "", 0, 0, 0),
            row("shop", "events", "tag", "FixedString(16)", "", "", "", 0, 0, 0),
            row("shop", "events", "ts", "DateTime64(3, 'UTC')", "MATERIALIZED", "now64(3)", "", 0, 0, 0),
            row("shop", "events", "state", "Enum8('new' = 1, 'paid' = 2)", "", "", "", 0, 0, 0),
            row("shop", "events", "doubled", "UInt64", "ALIAS", "id * 2", "", 0, 0, 0),
            row("shop", "events_daily", "day", "Date", "", "", "", 0, 0, 0),
            row("shop", "events_daily", "n", "UInt64", "", "", "", 0, 0, 0),
            row("shop", "mem", "x", "Int8", "", "", "", 0, 0, 0),
            row("shop", "remote", "id", "Int32", "", "", "", 0, 0, 0),
            row("shop", "v_users", "name", "String", "", "", "", 0, 0, 0),
            row("system", "tables", "name", "String", "", "", "", 0, 0, 0),
        )
    }
}
