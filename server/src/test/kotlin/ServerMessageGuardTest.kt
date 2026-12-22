package ch.nokillswit

import ch.nokillswit.FakePostgresServer.Companion.Field
import ch.nokillswit.FakePostgresServer.Companion.complete
import ch.nokillswit.FakePostgresServer.Companion.field
import ch.nokillswit.FakePostgresServer.Companion.fields
import ch.nokillswit.FakePostgresServer.Companion.frame
import ch.nokillswit.FakePostgresServer.Companion.notice
import ch.nokillswit.FakePostgresServer.Companion.notification
import ch.nokillswit.FakePostgresServer.Companion.parameter
import ch.nokillswit.FakePostgresServer.Companion.row
import ch.nokillswit.connectors.ServerMessageGuard
import ch.nokillswit.connectors.TooMuchReceivedException
import ch.nokillswit.connectors.UnexpectedMessageException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * What counts the messages a PostgreSQL server sends that nobody asked for, and sees each message as the driver does, on the bytes as
 * the driver reads them: where the driver would stop reading a message is where the message has to end.
 */
class ServerMessageGuardTest {
    private fun guarding(bytes: ByteArray, limit: Int = 3) = ServerMessageGuard(ByteArrayInputStream(bytes), limit)

    private fun ServerMessageGuard.readAllInPieces(size: Int): ByteArray {
        val read = ByteArrayOutputStream()
        val piece = ByteArray(size)
        while (true) {
            val count = read(piece, 0, size)
            if (count < 0) return read.toByteArray()
            read.write(piece, 0, count)
        }
    }

    private fun ServerMessageGuard.readAllOneByOne() {
        while (read() >= 0) Unit
    }

    /** What a statement is answered with, every kind of message the driver reads while it runs. */
    private val answer: ByteArray = listOf(
        frame('1', ByteArray(0)),
        frame('2', ByteArray(0)),
        frame('3', ByteArray(0)),
        frame('n', ByteArray(0)),
        frame('s', ByteArray(0)),
        frame('I', ByteArray(0)),
        frame('t', byteArrayOf(0, 2, 0, 0, 0, 23, 0, 0, 0, 25)),
        frame('t', byteArrayOf(0, 0)),
        fields("id", "name"),
        row("1", null, "three"),
        row(),
        complete("SELECT 3"),
        frame('E', "SERROR\u0000Mno\u0000\u0000".toByteArray()),
        frame('K', ByteArray(8)),
        frame('Z', "I".toByteArray()),
    ).reduce(ByteArray::plus)

    private val withAuthentication = frame('R', ByteArray(4)) + frame('R', byteArrayOf(0, 0, 0, 3)) +
        frame('R', byteArrayOf(0, 0, 0, 5, 1, 2, 3, 4)) + frame('R', byteArrayOf(0, 0, 0, 10) + "SCRAM-SHA-256\u0000\u0000".toByteArray()) +
        frame('R', byteArrayOf(0, 0, 0, 11) + "r=abc,s=def,i=4096".toByteArray()) + frame('R', byteArrayOf(0, 0, 0, 7))

    @Test
    fun `as many as the limit pass unchanged and the next one is too much`() {
        val within = notice("a") + notification("c", "p") + parameter("n", "v")

        assertContentEquals(within, guarding(within).readAllBytes())

        val failure = assertFailsWith<TooMuchReceivedException> { guarding(within + notice("b")).readAllBytes() }
        assertEquals("The server sent more than 3 notices, notifications, changed parameters and errors", failure.message)
    }

    @Test
    fun `an error is counted with them, because the driver chains the errors of a statement`() {
        val error = frame('E', "SERROR\u0000Mno\u0000\u0000".toByteArray())

        assertContentEquals(error + error, guarding(error + error, 2).readAllBytes())
        assertFailsWith<TooMuchReceivedException> { guarding(error + error + error, 2).readAllBytes() }
    }

    @Test
    fun `it makes no difference how the bytes arrive`() {
        val within = notice("a") + answer + notice("b") + withAuthentication + notice("c")
        for (size in listOf(1, 2, 3, 4, 5, 6, 7, 13, 64)) {
            assertContentEquals(within, guarding(within, 4).readAllInPieces(size), "pieces of $size")
            assertFailsWith<TooMuchReceivedException>("pieces of $size") { guarding(within + notice("d"), 4).readAllInPieces(size) }
        }
        assertFailsWith<TooMuchReceivedException> { guarding(within + notice("d"), 4).readAllOneByOne() }
    }

    @Test
    fun `every message of an honest answer is let through however many there are, and none of them is counted but the unasked`() {
        val many = (1..1000).map { answer }.reduce(ByteArray::plus)

        // Each answer has an error, which is counted.
        assertContentEquals(many, guarding(many, 1000).readAllBytes())
        assertContentEquals(withAuthentication, guarding(withAuthentication, 0).readAllBytes())
    }

    @Test
    fun `what is in a message is never taken for a message`() {
        val rows = (1..100).map { row("NAS", "\u0000\u0000\u0000\u0005N") }.reduce(ByteArray::plus)

        assertContentEquals(rows, guarding(rows, 0).readAllBytes())
    }

    /** The hole a declared length opens: a message the driver reads as two strings is declared as two gigabytes, and the flood follows. */
    @Test
    fun `a parameter that declares more than its two strings is refused, and no notice behind it is hidden`() {
        val huge = byteArrayOf('S'.code.toByte(), 0, 0, 1, 0) + "x\u0000y\u0000".toByteArray()

        assertFailsWith<UnexpectedMessageException> { guarding(huge + notice("a"), 1_000).readAllBytes() }
        assertFailsWith<UnexpectedMessageException> { guarding(huge + notice("a"), 1_000).readAllOneByOne() }
    }

    @Test
    fun `a message the driver reads by a size it knows is refused when it declares another`() {
        val declaredHuge = byteArrayOf(0, 0, 1, 0)
        for (type in "123nsI") {
            assertFailsWith<UnexpectedMessageException>("$type") { guarding(byteArrayOf(type.code.toByte()) + declaredHuge).readAllBytes() }
            assertFailsWith<UnexpectedMessageException>("$type with one") { guarding(frame(type, ByteArray(1))).readAllBytes() }
        }
        assertFailsWith<UnexpectedMessageException> { guarding(frame('Z', ByteArray(9))).readAllBytes() }
        assertFailsWith<UnexpectedMessageException> { guarding(frame('Z', ByteArray(0))).readAllBytes() }
        assertFailsWith<UnexpectedMessageException> { guarding(frame('K', ByteArray(9))).readAllBytes() }
        assertFailsWith<UnexpectedMessageException> { guarding(frame('K', ByteArray(7))).readAllBytes() }
    }

    @Test
    fun `a row, a description and a parameter list that do not end where they declare are refused`() {
        val short = row("abc").let { it.copyOf(it.size - 1) }
        val declared = { type: Char, payload: ByteArray, extra: Int -> frame(type, payload + ByteArray(extra)) }
        val cases = mapOf(
            "a row with a byte more than its values" to declared('D', row("abc").copyOfRange(5, row("abc").size), 1),
            "a row of a value longer than the message" to frame('D', byteArrayOf(0, 1, 0, 0, 0, 9, 1)),
            "a row that declares more values than it has" to frame('D', byteArrayOf(0, 2, 0, 0, 0, 0)),
            "a row of a value with a length under minus one" to frame('D', byteArrayOf(0, 1, -1, -1, -1, -2)),
            "a row that is cut" to short,
            "a description of a field more than it has" to frame('T', byteArrayOf(0, 2) + field(Field("id"))),
            "a description with a byte more" to frame('T', byteArrayOf(0, 1) + field(Field("id")) + 0),
            "a description without the end of a name" to frame('T', byteArrayOf(0, 1) + "id".toByteArray()),
            "a list of two parameters of one" to frame('t', byteArrayOf(0, 2, 0, 0, 0, 23)),
            "a list of one parameter of two" to frame('t', byteArrayOf(0, 1, 0, 0, 0, 23, 0, 0, 0, 25)),
            "a notification of one string" to frame('A', byteArrayOf(0, 0, 0, 7) + "channel\u0000".toByteArray()),
            "a notification of three" to frame('A', byteArrayOf(0, 0, 0, 7) + "a\u0000b\u0000c\u0000".toByteArray()),
            "a parameter of three strings" to frame('S', "a\u0000b\u0000c\u0000".toByteArray()),
            "a parameter without the end of the last" to frame('S', "a\u0000b".toByteArray()),
            "a notice with no end at all" to frame('N', ByteArray(0)),
            "a message of a length under the length itself" to byteArrayOf('N'.code.toByte(), 0, 0, 0, 3),
            "a message of a negative length" to byteArrayOf('D'.code.toByte(), -1, -1, -1, -1),
            "a message of a type that is not one" to frame('x', ByteArray(2)),
            "a copy that no statement of ours asked for" to frame('G', ByteArray(5)),
            "a copy of data" to frame('d', ByteArray(5)),
        )
        for ((what, bytes) in cases) {
            assertFailsWith<UnexpectedMessageException>(what) { guarding(bytes + notice("behind")).readAllBytes() }
        }
    }

    @Test
    fun `the answers of signing in end where the driver stops reading them`() {
        val cases = mapOf(
            "OK with something after it" to frame('R', byteArrayOf(0, 0, 0, 0, 1)),
            "a clear text request with something after it" to frame('R', byteArrayOf(0, 0, 0, 3, 1)),
            "a request for MD5 with no salt" to frame('R', byteArrayOf(0, 0, 0, 5)),
            "a request for MD5 with more than a salt" to frame('R', byteArrayOf(0, 0, 0, 5, 1, 2, 3, 4, 5)),
            "SASL with a list that does not end" to frame('R', byteArrayOf(0, 0, 0, 10) + "SCRAM-SHA-256\u0000".toByteArray()),
            "SASL with an empty first mechanism, which the driver reads on from into the next message" to
                frame('R', byteArrayOf(0, 0, 0, 10, 0)),
            "SASL with something after the list" to frame('R', byteArrayOf(0, 0, 0, 10) + "SCRAM-SHA-256\u0000\u0000x".toByteArray()),
            "an authentication that is cut before its code" to frame('R', byteArrayOf(0, 0)),
        )
        for ((what, bytes) in cases) {
            assertFailsWith<UnexpectedMessageException>(what) { guarding(bytes + notice("behind")).readAllBytes() }
        }
    }

    /** A row of one value, [bytes] long as a message without its type and length. */
    private fun bigRow(bytes: Int): ByteArray {
        val size = bytes - 6
        return frame('D', byteArrayOf(0, 1, 0, (size shr 16).toByte(), (size shr 8).toByte(), size.toByte()) + ByteArray(size))
    }

    /**
     * The driver's own limit trips before it has read a row it refuses, goes on in the middle of it, and then does not agree with the
     * guard on where the next message is.
     */
    @Test
    fun `a row that is declared larger than a fetch may be is refused before any of it is read, however consistent it is`() {
        // Two values; the length of the first starts with the type of a notice, which is what the driver would take for the next message.
        val row = byteArrayOf('D'.code.toByte(), 0x7F, -1, -1, -1, 0, 2, 'N'.code.toByte(), 0, 0, 5)
        val failure = assertFailsWith<TooMuchReceivedException> { guarding(row + notice("behind")).readAllBytes() }

        assertEquals("The server sent more than 16 MiB of rows at once", failure.message)
    }

    @Test
    fun `a value is at most four mebibytes, however small the row and the fetch it is in`() {
        val atMost = bigRow((4 shl 20) + 6)
        val tooMuch = bigRow((4 shl 20) + 7)

        assertContentEquals(atMost, guarding(atMost).readAllBytes())
        val failure = assertFailsWith<TooMuchReceivedException> { guarding(tooMuch + notice("behind")).readAllBytes() }
        assertEquals("The server sent a value of more than 4 MiB", failure.message)
    }

    @Test
    fun `the rows between two round trips are bounded in bytes and in number, and only a ready starts again`() {
        val row = bigRow(4 shl 20)
        val within = (1..3).map { row }.reduce(ByteArray::plus)
        val ready = frame('Z', "I".toByteArray())

        assertContentEquals(within, guarding(within).readAllBytes())
        val failure = assertFailsWith<TooMuchReceivedException> { guarding(within + row).readAllBytes() }
        assertEquals("The server sent more than 16 MiB of rows at once", failure.message)
        assertContentEquals(within + ready + within, guarding(within + ready + within).readAllBytes())
        // A command and a suspended portal are not the end of a round trip: the driver holds the rows of both until the ready.
        for (end in listOf(complete("SELECT 1"), frame('s', ByteArray(0)))) {
            assertFailsWith<TooMuchReceivedException>("$end") { guarding(within + end + within).readAllBytes() }
        }

        val rows = (1..5_000).map { row("a") }.reduce(ByteArray::plus)
        assertContentEquals(rows, guarding(rows).readAllBytes())
        val tooMany = assertFailsWith<TooMuchReceivedException> { guarding(rows + row("a")).readAllBytes() }
        assertEquals("The server sent more than 5000 rows at once", tooMany.message)
        assertContentEquals(rows + ready + rows, guarding(rows + ready + rows).readAllBytes())
        assertFailsWith<TooMuchReceivedException> { guarding(rows + complete("SELECT 1") + row("a")).readAllBytes() }
    }

    /** A value of no bytes is four declared bytes and an object of some twenty of heap in the driver: the values of a row are counted. */
    @Test
    fun `a row has at most as many values as the widest select has room for, however little each declares`() {
        val values = { count: Int -> frame('D', byteArrayOf((count shr 8).toByte(), count.toByte()) + ByteArray(4 * count)) }

        assertContentEquals(values(32), guarding(values(32)).readAllBytes())
        for (count in listOf(33, 1_000, 65_535)) {
            val failure = assertFailsWith<TooMuchReceivedException>("$count") { guarding(values(count) + notice("behind")).readAllBytes() }
            assertEquals("The server sent a row of more than 32 values", failure.message)
        }
        // Refused at the count, before one of the values: what is declared and what is sent do not matter.
        assertFailsWith<TooMuchReceivedException> { guarding(byteArrayOf('D'.code.toByte(), 0, 0, 0, 6, -1, -1)).readAllBytes() }
    }

    @Test
    fun `a message that is not a row is at most sixteen kibibytes, whatever it is`() {
        val huge = byteArrayOf(0x7F, -1, -1, -1)
        for (type in "NECSATRK") {
            val message = byteArrayOf(type.code.toByte()) + huge
            val failure = assertFailsWith<TooMuchReceivedException>("$type") { guarding(message).readAllBytes() }
            assertEquals("The server sent a message of more than 16 KiB that is not a row", failure.message)
        }
        val big = frame('N', ByteArray(16 shl 10))
        assertContentEquals(big, guarding(big).readAllBytes())
        assertFailsWith<TooMuchReceivedException> { guarding(frame('N', ByteArray((16 shl 10) + 1))).readAllBytes() }
        // 300 MB of a parameter, where it is two strings, as the hostile test of the connector has it.
        val parameter = byteArrayOf('S'.code.toByte(), 0x12, -1, -1, -1) + "x\u0000y\u0000".toByteArray()
        assertFailsWith<TooMuchReceivedException> { guarding(parameter).readAllBytes() }
    }

    /** A count and a size multiply: a thousand messages of 16 KiB would be 16 MiB, and the driver keeps more than the bytes. */
    @Test
    fun `the unasked messages may add up to a mebibyte and not more`() {
        val big = notice("x".repeat(2_000))
        val within = (1..500).map { big }.reduce(ByteArray::plus)

        assertContentEquals(within, guarding(within, 1_000).readAllBytes())
        val failure = assertFailsWith<TooMuchReceivedException> { guarding(within + within, 1_000).readAllBytes() }
        assertEquals("The server sent more than 1 MiB of notices, notifications, changed parameters and errors", failure.message)
        // What is not kept is not added up: rows and answers are as large as they are.
        val answered = (1..100).map { frame('C', ByteArray(10_000)) + frame('Z', "I".toByteArray()) }.reduce(ByteArray::plus)
        assertContentEquals(answered, guarding(answered, 1_000).readAllBytes())
    }

    @Test
    fun `a message cut in two by the end of the stream is no more than that`() {
        val half = notice("whole").dropLast(3).toByteArray()

        assertContentEquals(half, guarding(half, 1).readAllBytes())
    }
}
