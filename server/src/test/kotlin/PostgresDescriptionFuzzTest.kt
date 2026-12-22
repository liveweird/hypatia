package ch.nokillswit

import ch.nokillswit.FakePostgresServer.Companion.Field
import ch.nokillswit.FakePostgresServer.Companion.described
import ch.nokillswit.FakePostgresServer.Companion.field
import ch.nokillswit.FakePostgresServer.Companion.frame
import ch.nokillswit.FakePostgresServer.Moment
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ALLOWED_FIELD_TYPES
import ch.nokillswit.connectors.MAX_ROW_COLUMNS
import ch.nokillswit.connectors.PostgresConnector
import ch.nokillswit.connectors.ServerMessageGuard
import org.postgresql.core.Oid
import org.postgresql.jdbc.PgResultSet
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.sql.DriverManager
import java.util.Random
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The guard's reading of a description of columns against the driver's own, on a real driver connection: whatever bytes a server sends,
 * the driver never builds a field of a type outside `ALLOWED_FIELD_TYPES`, in another form than text, or more fields than a row may
 * have, and the guard ends a description the same way however the bytes are cut into reads.
 */
class PostgresDescriptionFuzzTest {
    private val connector = PostgresConnector()

    private val lawful = described(Field("a"), Field("é", Oid.BOOL), Field("", Oid.TEXT_ARRAY))

    /** What the guard does with [bytes] when the first read has [first] of them and each of the others [chunk]. */
    private fun guardAlone(bytes: ByteArray, first: Int, chunk: Int): String {
        var reads = 0
        val pieces = object : InputStream() {
            val input = ByteArrayInputStream(bytes)

            override fun read(): Int = input.read()

            override fun read(b: ByteArray, off: Int, len: Int): Int =
                input.read(b, off, minOf(len, maxOf(1, if (reads++ == 0) first else chunk)))
        }
        val guard = ServerMessageGuard(pieces, 1_000)
        var total = 0
        return try {
            while (true) {
                val count = guard.read(ByteArray(8_192), 0, 8_192)
                if (count < 0) return "let all $total bytes by"
                total += count
            }
            @Suppress("UNREACHABLE_CODE")
            ""
        } catch (e: java.io.IOException) {
            e.javaClass.simpleName + ": " + e.message
        }
    }

    @Test
    fun `however the bytes of a description are cut into reads the guard ends it the same way`() {
        val ready = frame('Z', "I".toByteArray())
        val manyFields = (0..MAX_ROW_COLUMNS).map { Field("c$it") }
        val messages = mapOf(
            "lawful" to lawful,
            "a type outside the set" to described(Field("a"), Field("b", Oid.BOOL), Field("x", 600_000)),
            "binary" to described(Field("a"), Field("b", Oid.BOOL, 1), Field("x")),
            "a format of 256" to described(Field("a", Oid.TEXT, 256)),
            "declared longer" to lawful.copyOf().also { it[4] = (it[4] + 1).toByte() },
            "declared shorter" to lawful.copyOf().also { it[4] = (it[4] - 1).toByte() },
            "three declared and two sent" to frame('T', byteArrayOf(0, 3) + field(Field("a")) + field(Field("b"))),
            "32 fields" to described(*manyFields.take(MAX_ROW_COLUMNS).toTypedArray()),
            "33 fields" to described(*manyFields.toTypedArray()),
        )
        for ((what, message) in messages) {
            val bytes = message + ready
            val whole = guardAlone(bytes, bytes.size, bytes.size)
            for (chunk in 1..bytes.size) assertEquals(whole, guardAlone(bytes, chunk, chunk), "$what, reads of $chunk")
            for (first in 1 until bytes.size) assertEquals(whole, guardAlone(bytes, first, bytes.size), "$what, split after $first")
        }
    }

    /** What the driver built from [description], or null where it was refused, the connection cut or nothing came of it. */
    private fun builtFrom(description: ByteArray): List<org.postgresql.core.Field>? =
        FakePostgresServer(at = Moment.NEVER).use { server ->
            server.answers = listOf(FakePostgresServer.Answer("probe!", description, emptySequence()))
            val target = server.target(TlsMode.DISABLED)
            val properties = connector.properties(target).apply { setProperty("socketTimeout", "3") }
            try {
                DriverManager.getConnection("jdbc:postgresql://127.0.0.1:${target.port}/x", properties).use { connection ->
                    connection.createStatement().use { statement ->
                        statement.executeQuery("SELECT 1 /* probe! */").use { rows ->
                            val fields = PgResultSet::class.java.getDeclaredField("fields").apply { isAccessible = true }
                            @Suppress("UNCHECKED_CAST")
                            (fields.get(rows.unwrap(PgResultSet::class.java)) as Array<org.postgresql.core.Field>).toList()
                        }
                    }
                }
            } catch (_: java.sql.SQLException) {
                null
            }
        }

    @Test
    fun `the driver never builds a field that the guard would not allow, whatever a server describes`() {
        val cases = mutableListOf(lawful)
        // Every byte after the type and length of the message, set to a few values.
        for (at in 5 until lawful.size) for (value in listOf(0, 1, 0x7F, 0xFF)) {
            if ((lawful[at].toInt() and 0xFF) != value) cases += lawful.copyOf().also { it[at] = value.toByte() }
        }
        // And descriptions made at random: counts, names of any bytes but zero, types in and out of the set, formats, wrong lengths.
        val random = Random(20_261_222)
        val allowed = ALLOWED_FIELD_TYPES.toList()
        repeat(RANDOM_CASES) {
            val count = if (random.nextInt(8) == 0) 30 + random.nextInt(6) else random.nextInt(5)
            val fields = (0 until count).map {
                val name = String(CharArray(random.nextInt(6)) { (1 + random.nextInt(126)).toChar() })
                val type = if (random.nextInt(4) == 0) random.nextInt() else allowed[random.nextInt(allowed.size)]
                val format = if (random.nextInt(5) == 0) intArrayOf(1, 2, 256, 257, 0xFFFF)[random.nextInt(5)] else 0
                Field(name, type, format)
            }
            cases += described(*fields.toTypedArray()).let { whole ->
                if (random.nextInt(10) == 0) whole.copyOf().also { it[4] = (it[4] + random.nextInt(5) - 2).toByte() } else whole
            }
        }

        val pool = Executors.newFixedThreadPool(THREADS)
        val outcomes = cases.map { description -> pool.submit<List<org.postgresql.core.Field>?> { builtFrom(description) } }
        val built = outcomes.mapNotNull { it.get(MINUTES, TimeUnit.MINUTES) }
        pool.shutdown()

        assertTrue(built.isNotEmpty(), "the driver built fields from none of ${cases.size}")
        assertTrue(built.size < cases.size, "the guard refused none of ${cases.size}")
        for (fields in built) {
            assertTrue(fields.size <= MAX_ROW_COLUMNS, "${fields.size} fields")
            for (field in fields) assertTrue(field.oid in ALLOWED_FIELD_TYPES && field.format == 0, "${field.oid}/${field.format}")
        }
    }

    private companion object {
        const val RANDOM_CASES = 600
        const val THREADS = 8
        const val MINUTES = 3L
    }
}
