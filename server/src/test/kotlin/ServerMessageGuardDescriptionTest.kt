package ch.nokillswit

import ch.nokillswit.FakePostgresServer.Companion.Field
import ch.nokillswit.FakePostgresServer.Companion.described
import ch.nokillswit.FakePostgresServer.Companion.field
import ch.nokillswit.FakePostgresServer.Companion.frame
import ch.nokillswit.FakePostgresServer.Companion.notice
import ch.nokillswit.connectors.ALLOWED_FIELD_TYPES
import ch.nokillswit.connectors.MAX_ROW_COLUMNS
import ch.nokillswit.connectors.ServerMessageGuard
import ch.nokillswit.connectors.TooMuchReceivedException
import ch.nokillswit.connectors.UnexpectedDescriptionException
import ch.nokillswit.connectors.UnexpectedDescriptionException.Reason
import ch.nokillswit.connectors.UnexpectedMessageException
import org.postgresql.core.Oid
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The description of columns (`T`) that the guard lets by: every column in text form and of a type that Hypatia's own selects get from
 * PostgreSQL, so that the driver never has a type it has to ask the server the name of, and keep what it is told. The layout of the
 * message is read exactly: a count, then of each field a name and a zero, the table (4 bytes), its column (2), the type (4), the size (2),
 * the modifier (4) and the format (2).
 */
class ServerMessageGuardDescriptionTest {
    private fun guarding(bytes: ByteArray) = ServerMessageGuard(ByteArrayInputStream(bytes))

    /** What the guard does with [bytes], read in pieces of [size] (0: all at once, 1: a byte at a time through `read()`). */
    private fun outcome(bytes: ByteArray, size: Int = 0): String = try {
        val guard = guarding(bytes)
        when (size) {
            0 -> guard.readAllBytes()
            1 -> ByteArrayOutputStream().also { out ->
                generateSequence { guard.read().takeIf { it >= 0 } }.forEach(out::write)
            }.toByteArray()
            else -> ByteArrayOutputStream().also { out ->
                val piece = ByteArray(size)
                while (true) {
                    val count = guard.read(piece, 0, size)
                    if (count < 0) break
                    out.write(piece, 0, count)
                }
            }.toByteArray()
        }.let { if (it.contentEquals(bytes)) ACCEPTED else "changed" }
    } catch (e: UnexpectedDescriptionException) {
        e.reason.name
    } catch (_: UnexpectedMessageException) {
        MALFORMED
    } catch (_: TooMuchReceivedException) {
        TOO_MANY
    }

    private fun description(vararg fields: Field) = described(*fields)

    @Test
    fun `a description of columns in text form and of the types of the selects passes, however the bytes arrive`() {
        val every = description(*ALLOWED_FIELD_TYPES.map { Field("c$it", it) }.toTypedArray())
        val honest = description(
            Field("oid", Oid.OID), Field("name", Oid.NAME), Field("comment", Oid.TEXT), Field("columns", Oid.TEXT_ARRAY),
        )

        for (bytes in listOf(every, honest, description(), description(Field(""))) ) {
            for (size in listOf(0, 1, 2, 3, 5, 7, 18, 19, 64)) {
                assertEquals(ACCEPTED, outcome(bytes + notice("behind"), size), "pieces of $size")
            }
        }
    }

    @Test
    fun `a type that no select of the connector returns is refused, whoever it belongs to`() {
        // Zero is no type; the next ones are int4[] and varchar (in the driver's own table, so named without a question, and still
        // not ours), an array of names and one of jsonb, and numbers that only a server of its own makes up.
        val others = listOf(0, 1, Oid.INT4_ARRAY, Oid.VARCHAR, Oid.NAME_ARRAY, Oid.JSONB, 2_950, 600_000, Int.MAX_VALUE, Int.MIN_VALUE, -1)
        for (type in others) {
            assertEquals(Reason.UNKNOWN_TYPE.name, outcome(description(Field("c", type)) + notice("behind")), "type $type")
            // After a column of a type that is allowed, and as the last of several.
            assertEquals(Reason.UNKNOWN_TYPE.name, outcome(description(Field("a"), Field("b", type)) + notice("behind")), "second of $type")
        }
    }

    @Test
    fun `the allowed types hold no array but the one a select returns`() {
        val arrays = ALLOWED_FIELD_TYPES.filter { it in ARRAY_OIDS }

        assertEquals(listOf(Oid.TEXT_ARRAY), arrays)
    }

    @Test
    fun `a column that is not in text form is refused, whatever its type and however it says so`() {
        // 1 is binary; 2 and the rest are no format at all, a negative number is two bytes of ones, and 256 has a zero last byte.
        for (format in listOf(1, 2, 3, 255, 256, 257, 0x7FFF, 0x8000, 0xFFFF, -1)) {
            val bytes = description(Field("c", Oid.TEXT, format)) + notice("behind")
            assertEquals(Reason.BINARY_FORMAT.name, outcome(bytes), "format $format")
            val second = description(Field("a"), Field("b", Oid.INT4, format)) + notice("behind")
            assertEquals(Reason.BINARY_FORMAT.name, outcome(second), "$format")
        }
    }

    @Test
    fun `a column of a wrong type and of a binary format is said to be of the wrong type, which is seen first`() {
        assertEquals(Reason.UNKNOWN_TYPE.name, outcome(description(Field("c", 600_000, 1))))
    }

    @Test
    fun `the refusal says why in its own words and carries nothing of the description`() {
        val canary = "canary-column-name"
        val unknown = assertFailsWith<UnexpectedDescriptionException> { guarding(description(Field(canary, 600_000))).readAllBytes() }
        val binary = assertFailsWith<UnexpectedDescriptionException> { guarding(description(Field(canary, Oid.TEXT, 1))).readAllBytes() }

        assertEquals(Reason.UNKNOWN_TYPE, unknown.reason)
        assertEquals(Reason.BINARY_FORMAT, binary.reason)
        for (failure in listOf(unknown, binary)) {
            assertTrue(canary !in failure.toString(), "${failure.message}")
            assertEquals(failure.reason.detail, failure.message)
        }
        assertTrue(unknown.message != binary.message)
    }

    @Test
    fun `no more columns than a row may have`() {
        val within = description(*(1..MAX_ROW_COLUMNS).map { Field("c$it") }.toTypedArray())
        val beyond = description(*(1..MAX_ROW_COLUMNS + 1).map { Field("c$it") }.toTypedArray())

        assertEquals(ACCEPTED, outcome(within + notice("behind")))
        assertEquals(ACCEPTED, outcome(within, 1))
        assertEquals(TOO_MANY, outcome(beyond))
        // Said at the count, before a field of it: the declared 65,535 and what is sent do not matter.
        assertEquals(TOO_MANY, outcome(frame('T', byteArrayOf(-1, -1))))
        assertEquals(TOO_MANY, outcome(byteArrayOf('T'.code.toByte(), 0, 0, 0, 6, 0, 33)))
    }

    @Test
    fun `a description that does not end where its fields do is refused as a message of no PostgreSQL server`() {
        val one = field(Field("id"))
        val cases = mapOf(
            "a name with no end" to frame('T', byteArrayOf(0, 1) + "id".toByteArray()),
            "a field cut after its name" to frame('T', byteArrayOf(0, 1) + "id".toByteArray() + 0),
            "a field of one byte less than it has" to frame('T', byteArrayOf(0, 1) + one.copyOf(one.size - 1)),
            "a field of seventeen bytes after its name" to frame('T', byteArrayOf(0, 1) + "id".toByteArray() + 0 + ByteArray(17)),
            "a field of one byte more" to frame('T', byteArrayOf(0, 1) + one + 0),
            "two fields declared and one sent" to frame('T', byteArrayOf(0, 2) + one),
            "none declared and one sent" to frame('T', byteArrayOf(0, 0) + one),
            "one declared and two sent" to frame('T', byteArrayOf(0, 1) + one + one),
            "no count at all" to frame('T', ByteArray(0)),
            "half of a count" to frame('T', byteArrayOf(0)),
            "a length under the length itself" to byteArrayOf('T'.code.toByte(), 0, 0, 0, 3),
            "a negative length" to byteArrayOf('T'.code.toByte(), -1, -1, -1, -1),
        )
        for ((what, bytes) in cases) {
            for (size in listOf(0, 1)) assertEquals(MALFORMED, outcome(bytes + notice("behind"), size), "$what, pieces of $size")
        }
    }

    @Test
    fun `a description that declares a length other than its own is not read on from where it says`() {
        val bytes = description(Field("id"))
        // Longer: the next message (a notice) is taken as the end of this one, and ends it where the description does not.
        val longer = bytes.copyOf().also { it[4] = (it[4] + 3).toByte() } + notice("behind")
        // Shorter: the description is cut in the middle of the 18 bytes.
        val shorter = bytes.copyOf().also { it[4] = (it[4] - 3).toByte() } + notice("behind")

        assertEquals(MALFORMED, outcome(longer))
        assertEquals(MALFORMED, outcome(shorter))
        assertEquals(MALFORMED, outcome(longer, 1))
        assertEquals(MALFORMED, outcome(shorter, 1))
    }

    /** A message of the stream that is not a description is not looked at as one, and a description in a row is a value. */
    @Test
    fun `what looks like a description inside a row or a notice is no description`() {
        val inside = frame('D', byteArrayOf(0, 1) + byteArrayOf(0, 0, 0, 25) + ByteArray(25) { if (it == 0) 'T'.code.toByte() else 7 })

        assertEquals(ACCEPTED, outcome(inside))
        assertEquals(ACCEPTED, outcome(notice("T" + "\u0000".repeat(20))))
    }

    /**
     * The guard against a reference that reads the layout of a description only as the specification does: every byte of a description
     * of two fields, set to every value, and the two have to agree on what becomes of it, read in one piece and a byte at a time.
     */
    @Test
    fun `the guard and a plain reading of the layout agree on every single byte of a description changed to any value`() {
        val original = description(Field("oid", Oid.OID), Field("columns", Oid.TEXT_ARRAY))
        val body = HEADER_BYTES
        var refused = 0
        for (at in body until original.size) {
            for (value in 0..255) {
                val bytes = original.copyOf().also { it[at] = value.toByte() }
                val expected = reference(bytes.copyOfRange(body, bytes.size))
                if (expected != ACCEPTED) refused++
                assertEquals(expected, outcome(bytes), "byte $at set to $value")
                assertEquals(expected, outcome(bytes, 1), "byte $at set to $value, one by one")
            }
        }
        assertTrue(refused > 0)
    }

    /** What PostgreSQL's protocol says of a RowDescription's payload, with the rules of the guard on top, read plainly. */
    private fun reference(payload: ByteArray): String {
        var at = 0
        fun byte() = payload[at++].toInt() and BYTE
        val count = (byte() shl 8) or byte()
        if (count > MAX_ROW_COLUMNS) return TOO_MANY
        repeat(count) {
            while (at < payload.size && payload[at].toInt() != 0) at++
            if (at >= payload.size) return MALFORMED
            at++
            if (payload.size - at < FIELD) return MALFORMED
            at += TABLE_AND_COLUMN
            val type = (byte() shl 24) or (byte() shl 16) or (byte() shl 8) or byte()
            if (type !in ALLOWED_FIELD_TYPES) return Reason.UNKNOWN_TYPE.name
            at += SIZE_AND_MODIFIER
            if (((byte() shl 8) or byte()) != 0) return Reason.BINARY_FORMAT.name
        }
        return if (at == payload.size) ACCEPTED else MALFORMED
    }

    @Test
    fun `descriptions in the middle of an honest answer, of any number of fields, do not change what the rest of it is`() {
        val answer = listOf(
            frame('1', ByteArray(0)),
            frame('t', byteArrayOf(0, 0)),
            description(Field("a", Oid.INT8), Field("b", Oid.BOOL)),
            frame('2', ByteArray(0)),
            description(Field("a", Oid.INT8), Field("b", Oid.BOOL)),
            FakePostgresServer.row("1", "t"),
            FakePostgresServer.complete("SELECT 1"),
            frame('Z', "T".toByteArray()),
        ).reduce(ByteArray::plus)

        assertContentEquals(answer, guarding(answer).readAllBytes())
        assertEquals(ACCEPTED, outcome(answer, 1))
    }

    private companion object {
        const val ACCEPTED = "accepted"
        const val MALFORMED = "malformed"
        const val TOO_MANY = "too many"
        const val BYTE = 0xFF
        const val HEADER_BYTES = 5
        const val FIELD = 18
        const val TABLE_AND_COLUMN = 6
        const val SIZE_AND_MODIFIER = 6

        /** The oids of the arrays that PostgreSQL's driver has in its own table, which is every array the selects could name. */
        val ARRAY_OIDS = setOf(
            Oid.INT2_ARRAY, Oid.INT4_ARRAY, Oid.INT8_ARRAY, Oid.OID_ARRAY, Oid.TEXT_ARRAY, Oid.NAME_ARRAY, Oid.BOOL_ARRAY,
            Oid.VARCHAR_ARRAY, Oid.BPCHAR_ARRAY, Oid.FLOAT4_ARRAY, Oid.FLOAT8_ARRAY, Oid.NUMERIC_ARRAY, Oid.JSON_ARRAY,
            Oid.JSONB_ARRAY, Oid.BYTEA_ARRAY,
        )
    }
}
