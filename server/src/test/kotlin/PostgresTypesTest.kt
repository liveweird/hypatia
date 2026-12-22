package ch.nokillswit

import ch.nokillswit.connectors.ALLOWED_FIELD_TYPES
import ch.nokillswit.connectors.FETCH_ROWS
import ch.nokillswit.connectors.MAX_RESULTS_PER_EXCHANGE
import ch.nokillswit.connectors.PostgresConnector
import ch.nokillswit.connectors.postgresSelects
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.sql.DriverManager
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList
import org.postgresql.core.Oid
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `ALLOWED_FIELD_TYPES` against a real PostgreSQL (`PostgresTestSupport.IMAGE`: the pinned version, or the one `-Dpostgres.image`
 * names): what
 * every select of the connector, and every statement the driver sends of itself, gets back is a column in text form of a type in the
 * set, and every type in the set is one that some select gets. A new select that returns another type, or a new PostgreSQL that answers
 * with one, is a red test here and not an import that a server refuses in production; a type nobody returns is not allowed.
 *
 * What a server describes is read from what it sends, on a connection that passes through [DescriptionRecorder]: the description that the
 * driver reads is the one that the guard judges, and nothing of the driver's own metadata (which says what a statement would return,
 * with every column in text form whatever is asked) stands in for it.
 */
class PostgresTypesTest {
    private val everyStatementOfHypatia: List<String> = postgresSelects() + "SHOW server_version"

    private fun noticeOf(seen: List<Seen>) = seen.joinToString { "${it.label}:${it.type}/${it.format}" }

    @Test
    fun `every select of the connector gets columns in text form of the allowed types, and every allowed type is got by one`() {
        val source = PostgresSource.create().also { it.buildStore() }
        try {
            DescriptionRecorder(source.host, source.port).use { proxy ->
                val properties = Properties().apply {
                    setProperty("user", PostgresTestSupport.user)
                    setProperty("password", PostgresTestSupport.password)
                    setProperty("sslmode", "disable")
                    setProperty("gssEncMode", "disable")
                }
                val url = "jdbc:postgresql://127.0.0.1:${proxy.port}/${source.databaseName}"
                DriverManager.getConnection(url, properties).use { connection ->
                    connection.autoCommit = false
                    val described = mutableListOf<List<Seen>>()
                    for (sql in everyStatementOfHypatia) {
                        val before = proxy.seen.size
                        connection.createStatement().use { statement ->
                            // As the connector reads: in portions, so that the portal is described as a connector's is.
                            statement.fetchSize = FETCH_ROWS
                            statement.executeQuery(sql).use { rows -> while (rows.next()) Unit }
                        }
                        described += listOf(proxy.seen.drop(before))
                    }
                    connection.rollback()
                    // Statement by statement and column by column, in order: a column that is described as another type of the set
                    // is a server that does not describe it as PostgreSQL does, whatever the set says.
                    assertEquals(EXPECTED.size, described.size)
                    for ((index, columns) in described.withIndex()) {
                        assertEquals(EXPECTED[index], columns.map { it.label to it.type }, everyStatementOfHypatia[index].trim().take(60))
                    }
                }

                val seen = proxy.seen.toList()
                val statements = everyStatementOfHypatia.size
                assertTrue(seen.size >= statements, "${seen.size} descriptions for $statements statements")
                val notAllowed = seen.filter { it.type !in ALLOWED_FIELD_TYPES }
                assertTrue(notAllowed.isEmpty(), "types that are not in ALLOWED_FIELD_TYPES: ${noticeOf(notAllowed)}")
                val binary = seen.filter { it.format != 0 }
                assertTrue(binary.isEmpty(), "columns that are not in text form: ${noticeOf(binary)}")
                val gotten = seen.map { it.type }.toSet()
                assertEquals(ALLOWED_FIELD_TYPES, gotten, "an allowed type that no select gets, or the other way round")
            }
        } finally {
            source.close()
        }
    }

    @Test
    fun `an import and a connection test of the connector pass the guard against a real server, over the same recorder`() {
        val source = PostgresSource.create().also { it.buildStore() }
        try {
            DescriptionRecorder(source.host, source.port).use { proxy ->
                val connector = PostgresConnector()
                val target = source.target(hostName = "127.0.0.1", portNumber = proxy.port)

                val facts = connector.test(target)
                val schemas = connector.read(target)

                assertTrue(facts.schemas.containsAll(listOf("sales", "hr")), "${facts.schemas}")
                assertTrue(schemas.flatMap { it.tables }.isNotEmpty(), "nothing was read")
                val seen = proxy.seen.toList()
                // What the guard let by is what it was told to: nothing was refused, and nothing of another type or form was described.
                assertTrue(seen.all { it.type in ALLOWED_FIELD_TYPES && it.format == 0 }, noticeOf(seen))
                // The most that an honest exchange has of the messages that the guard counts (`MAX_RESULTS_PER_EXCHANGE`), with room.
                val most = "TC3".associateWith { type -> proxy.exchanges.maxOf { it[type] ?: 0 } }
                assertTrue(most.values.all { it <= MAX_RESULTS_PER_EXCHANGE / 2 }, "the most of each in one exchange: $most")
                assertTrue(seen.size >= everyStatementOfHypatia.size, "${seen.size} descriptions")
            }
        } finally {
            source.close()
        }
    }

    @Test
    fun `the allowed types are the types the selects return by name too, which is how a new one is found`() {
        val source = PostgresSource.create()
        try {
            source.admin().use { connection ->
                val names = connection.createStatement().use { statement ->
                    val oids = ALLOWED_FIELD_TYPES.joinToString()
                    statement.executeQuery("SELECT oid, typname, typcategory FROM pg_catalog.pg_type WHERE oid = ANY(ARRAY[$oids])")
                        .use { rows -> buildList { while (rows.next()) add(Triple(rows.getInt(1), rows.getString(2), rows.getString(3))) } }
                }

                // Every oid is a type of the catalog itself (they are the same in every PostgreSQL), and the arrays among them are one.
                assertEquals(ALLOWED_FIELD_TYPES, names.map { it.first }.toSet(), "an oid of the set is no type in this PostgreSQL: $names")
                assertEquals(listOf("_text"), names.filter { it.third == "A" }.map { it.second })
            }
        } finally {
            source.close()
        }
    }

    private companion object {
        /** What each of [everyStatementOfHypatia] describes, by label and type, in the order of the columns: what PostgreSQL 18 says. */
        val EXPECTED: List<List<Pair<String, Int>>> = listOf(
            listOf("oid" to Oid.OID, "name" to Oid.NAME, "comment" to Oid.TEXT),
            listOf(
                "oid" to Oid.OID, "schema_oid" to Oid.OID, "name" to Oid.NAME, "relkind" to Oid.TEXT, "comment" to Oid.TEXT,
                "row_estimate" to Oid.INT8,
            ),
            listOf(
                "table_oid" to Oid.OID, "position" to Oid.INT2, "name" to Oid.NAME, "type_oid" to Oid.OID, "data_type" to Oid.TEXT,
                "type_name" to Oid.TEXT, "base_name" to Oid.NAME, "fixed_length" to Oid.INT2, "modifier" to Oid.INT4,
                "not_null" to Oid.BOOL, "generated" to Oid.TEXT, "identity" to Oid.TEXT, "default_expression" to Oid.TEXT,
                "comment" to Oid.TEXT, "bytes_per_char" to Oid.INT4,
            ),
            listOf(
                "table_oid" to Oid.OID, "name" to Oid.NAME, "type" to Oid.TEXT, "target_oid" to Oid.OID, "definition" to Oid.TEXT,
                "columns" to Oid.TEXT_ARRAY, "target_columns" to Oid.TEXT_ARRAY,
            ),
            listOf(
                "table_oid" to Oid.OID, "name" to Oid.NAME, "is_unique" to Oid.BOOL, "definition" to Oid.TEXT,
                "columns" to Oid.TEXT_ARRAY,
            ),
            listOf("view_oid" to Oid.OID, "rule_length" to Oid.INT4),
            listOf("view_oid" to Oid.OID, "rule" to Oid.TEXT),
            listOf("type_oid" to Oid.OID, "value" to Oid.TEXT),
            listOf("view_oid" to Oid.OID, "source_oid" to Oid.OID),
            listOf("server_version" to Oid.TEXT),
        )
    }

    /** A description of a column as the server sent it. */
    private data class Seen(val label: String, val type: Int, val format: Int)

    /**
     * A TCP relay to the server that reads, on the way, every description of columns it sends (`T`), and no more than that. It takes one
     * connection after the other, and what it sees is what the driver would read.
     */
    private class DescriptionRecorder(private val host: String, private val serverPort: Int) : Closeable {
        val seen = CopyOnWriteArrayList<Seen>()

        /** For each exchange (what the server sends up to and with a `Z`), how many messages of each type it sent. */
        val exchanges = CopyOnWriteArrayList<Map<Char, Int>>()
        private var counts = HashMap<Char, Int>()
        private val listener = ServerSocket(0, BACKLOG, InetAddress.getLoopbackAddress())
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
                val from = server.getInputStream()
                val to = client.getOutputStream()
                while (true) {
                    val count = from.read(buffer)
                    if (count < 0) break
                    // Noted before it is passed on: what the client has read is then always what is recorded.
                    pending = readMessages(pending + buffer.copyOf(count))
                    to.write(buffer, 0, count)
                    to.flush()
                }
            }
        }

        /** Notes the descriptions among the whole messages at the front of [bytes], and returns what is left of it. */
        private fun readMessages(bytes: ByteArray): ByteArray {
            var at = 0
            while (bytes.size - at >= HEADER) {
                val length = ByteBuffer.wrap(bytes, at + 1, Int.SIZE_BYTES).int
                if (bytes.size - at < 1 + length) break
                val type = bytes[at].toInt().toChar()
                counts.merge(type, 1, Int::plus)
                if (type == 'Z') {
                    exchanges += counts
                    counts = HashMap()
                }
                if (type == 'T') noteDescription(ByteBuffer.wrap(bytes, at + HEADER, length - Int.SIZE_BYTES))
                at += 1 + length
            }
            return bytes.copyOfRange(at, bytes.size)
        }

        private fun noteDescription(message: ByteBuffer) {
            repeat(message.short.toInt() and SHORT_MASK) {
                val label = StringBuilder()
                var next = message.get().toInt()
                while (next != 0) {
                    label.append(next.toChar())
                    next = message.get().toInt()
                }
                message.position(message.position() + TABLE_AND_COLUMN)
                val type = message.int
                message.position(message.position() + SIZE_AND_MODIFIER)
                seen += Seen(label.toString(), type, message.short.toInt() and SHORT_MASK)
            }
        }

        override fun close() = listener.close()

        private companion object {
            const val BACKLOG = 4
            const val CHUNK = 64 * 1024
            const val HEADER = 5
            const val TABLE_AND_COLUMN = 6
            const val SIZE_AND_MODIFIER = 6
            const val SHORT_MASK = 0xFFFF
        }
    }
}
