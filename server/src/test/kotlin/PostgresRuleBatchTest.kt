package ch.nokillswit

import ch.nokillswit.connectors.PostgresConnector
import ch.nokillswit.connectors.SchemaSnapshot
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The round trips of an import of many views, against a real PostgreSQL: the rules of short views come in a few batches, and the long
 * ones a few at a time. A round trip is what the server ends with a `ReadyForQuery`, counted by a relay on the way.
 */
class PostgresRuleBatchTest {
    private val small = 1_500
    private val columnsOfAHugeView = 1_100
    private val huge = 3

    private fun build(source: PostgresSource) {
        source.execute("CREATE TABLE t (id int, name text)")
        source.execute(*Array(small) { "CREATE VIEW small_$it AS SELECT id, name FROM t WHERE id > $it" })
        val wide = (1..columnsOfAHugeView).joinToString { "(id + $it) * 2 AS c$it" }
        source.execute(*Array(huge) { "CREATE VIEW huge_$it AS SELECT $wide FROM t" })
    }

    private fun lengths(source: PostgresSource): List<Int> = source.admin().use { connection ->
        connection.createStatement().use { statement ->
            val query = "SELECT length(ev_action::text) FROM pg_rewrite " +
                "WHERE rulename = '_RETURN' AND ev_class::regclass::text ~ '^(small|huge)_'"
            statement.executeQuery(query).use { rows -> buildList { while (rows.next()) add(rows.getInt(1)) } }
        }
    }

    private fun read(source: PostgresSource): Pair<List<SchemaSnapshot>, Int> {
        ExchangeCounter(source.host, source.port).use { relay ->
            val started = System.nanoTime()
            val schemas = PostgresConnector().read(source.target(hostName = "127.0.0.1", portNumber = relay.port))
            println("rule batches: ${relay.exchanges.get()} round trips, ${(System.nanoTime() - started) / 1_000_000} ms")
            return schemas to relay.exchanges.get()
        }
    }

    @Test
    fun `an import of many short views and a few huge ones takes a few round trips, and reads every rule`() {
        PostgresSource.create().use { source ->
            build(source)
            val sizes = lengths(source)
            println("rule batches: ${sizes.count { it < 10_000 }} short rules of ${sizes.min()} to ${sizes.filter { it < 10_000 }.max()} " +
                "characters, ${sizes.count { it >= 10_000 }} long ones of ${sizes.max()}")

            val (schemas, exchanges) = read(source)

            val views = schemas.flatMap { it.tables }.filter { it.name.contains("_") && !it.name.startsWith("t") }
            assertEquals(small + huge, views.size)
            // Every view column knows its source: the rules were all read, in whatever order.
            assertTrue(views.all { view -> view.columns.all { it.derivedFrom.isNotEmpty() } })
            assertTrue(exchanges <= MOST_EXCHANGES, "$exchanges round trips for ${small + huge} views")
        }
    }

    /** Counts what the server ends with a `ReadyForQuery`, for every connection that goes through it. */
    private class ExchangeCounter(private val host: String, private val serverPort: Int) : Closeable {
        val exchanges = AtomicInteger()
        private val listener = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        val port: Int get() = listener.localPort

        init {
            thread(isDaemon = true) {
                while (true) {
                    val client = runCatching { listener.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) { runCatching { relay(client) } }
                }
            }
        }

        private fun relay(client: Socket) = client.use {
            Socket(host, serverPort).use { server ->
                thread(isDaemon = true) { runCatching { client.getInputStream().transferTo(server.getOutputStream()) } }
                var pending = ByteArray(0)
                val buffer = ByteArray(CHUNK)
                while (true) {
                    val count = server.getInputStream().read(buffer)
                    if (count < 0) break
                    pending = count(pending + buffer.copyOf(count))
                    client.getOutputStream().write(buffer, 0, count)
                    client.getOutputStream().flush()
                }
            }
        }

        private fun count(bytes: ByteArray): ByteArray {
            var at = 0
            while (bytes.size - at >= HEADER) {
                val length = ByteBuffer.wrap(bytes, at + 1, Int.SIZE_BYTES).int
                if (bytes.size - at < 1 + length) break
                if (bytes[at].toInt().toChar() == 'Z') exchanges.incrementAndGet()
                at += 1 + length
            }
            return bytes.copyOfRange(at, bytes.size)
        }

        override fun close() = listener.close()

        private companion object {
            const val CHUNK = 64 * 1024
            const val HEADER = 5
        }
    }

    private companion object {
        /**
         * What it takes: about 50 for signing in and for the tables, columns, keys, indexes and sources of the 1,503 views and the table
         * (they are read 250 rows at a time), and about 8 for the rules. Before the rules came in batches it was 553: one for every
         * three views.
         */
        const val MOST_EXCHANGES = 70
    }
}
