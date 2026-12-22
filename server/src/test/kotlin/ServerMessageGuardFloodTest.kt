package ch.nokillswit

import ch.nokillswit.FakePostgresServer.Companion.Field
import ch.nokillswit.FakePostgresServer.Companion.complete
import ch.nokillswit.FakePostgresServer.Companion.described
import ch.nokillswit.FakePostgresServer.Companion.frame
import ch.nokillswit.FakePostgresServer.Companion.notice
import ch.nokillswit.connectors.MAX_AUTHENTICATION_MESSAGES
import ch.nokillswit.connectors.MAX_RESULTS_PER_EXCHANGE
import ch.nokillswit.connectors.ReadInterruptedException
import ch.nokillswit.connectors.ServerMessageGuard
import ch.nokillswit.connectors.UnexpectedMessageException
import java.io.ByteArrayInputStream
import java.io.InputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * What the driver does not limit: descriptions of columns (`T`), commands that completed (`C`) and closed statements (`3`), of which a
 * server may send any number between two `ReadyForQuery`. Each is kept or walked over by the driver, so the guard lets by what one
 * exchange of Hypatia's can have of them, and a thread that was interrupted reads no further.
 */
class ServerMessageGuardFloodTest {
    private fun guarding(bytes: ByteArray) = ServerMessageGuard(ByteArrayInputStream(bytes))

    private val description = described(Field("a"), Field("b"))
    private val ready = frame('Z', "I".toByteArray())

    private val messages = mapOf(
        'T' to description,
        'C' to complete("SET"),
        '3' to frame('3', ByteArray(0)),
    )

    private fun times(message: ByteArray, count: Int) = (1..count).map { message }.fold(ByteArray(0), ByteArray::plus)

    @Test
    fun `an exchange has as many of each as the limit and not one more, however the bytes arrive`() {
        for ((type, message) in messages) {
            val within = times(message, MAX_RESULTS_PER_EXCHANGE)
            assertContentEquals(within, guarding(within).readAllBytes(), "$type")
            assertFailsWith<UnexpectedMessageException>("$type") { guarding(within + message + notice("behind")).readAllBytes() }
            val oneByOne = guarding(within + message)
            assertFailsWith<UnexpectedMessageException>("$type, one by one") { while (oneByOne.read() >= 0) Unit }
            val inPieces = guarding(within + message)
            val piece = ByteArray(3)
            assertFailsWith<UnexpectedMessageException>("$type, in pieces") { while (inPieces.read(piece, 0, piece.size) >= 0) Unit }
        }
    }

    /** `T` and `C` in turn and no `Z`, which a hostile server answers `BEGIN` with: 6,468 pairs were 90 MiB in the driver's heap. */
    @Test
    fun `descriptions and commands that never end in a ready are refused at the first more than an exchange has`() {
        val pair = description + complete("SET")
        val flood = times(pair, 20_000)

        assertFailsWith<UnexpectedMessageException> { guarding(flood).readAllBytes() }
        // The refusal is at the fifth description, which is before the fifth command: nothing of the rest is read.
        val input = ByteArrayInputStream(flood)
        assertFailsWith<UnexpectedMessageException> { ServerMessageGuard(input).readAllBytes() }
        assertTrue(input.available() > flood.size - 64 * 1024, "${input.available()} bytes of ${flood.size} left")
    }

    @Test
    fun `a ready starts the count again, and each kind is counted of its own`() {
        val full = messages.values.map { times(it, MAX_RESULTS_PER_EXCHANGE) }.fold(ByteArray(0), ByteArray::plus)
        val answer = (1..50).map { full + ready }.fold(ByteArray(0), ByteArray::plus)

        assertContentEquals(answer, guarding(answer).readAllBytes())
        val command = complete("SET")
        val tooMany = times(command, MAX_RESULTS_PER_EXCHANGE) + ready + times(command, MAX_RESULTS_PER_EXCHANGE + 1)
        assertFailsWith<UnexpectedMessageException> { guarding(tooMany).readAllBytes() }
    }

    /** An endless supply of what is lawful, which is all a server needs to keep a thread of ours reading after it was cancelled. */
    private class Endless(private val message: ByteArray) : InputStream() {
        private var at = 0

        override fun read(): Int = message[at++ % message.size].toInt() and 0xFF

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            for (i in 0 until len) b[off + i] = message[at++ % message.size]
            return len
        }
    }

    @Test
    fun `a thread that was interrupted reads no more, though the server keeps it supplied`() {
        val guard = ServerMessageGuard(Endless(frame('Z', "I".toByteArray())))
        val buffer = ByteArray(64)
        // Lawful and endless until the thread is interrupted.
        repeat(1_000) { assertEquals(buffer.size, guard.read(buffer, 0, buffer.size)) }

        var failure: Throwable? = null
        val reader = Thread {
            try {
                while (true) guard.read(buffer, 0, buffer.size)
            } catch (e: ReadInterruptedException) {
                failure = e
            }
        }
        reader.start()
        reader.interrupt()
        reader.join(10_000)

        assertTrue(failure is ReadInterruptedException, "$failure")
    }

    @Test
    fun `both reads stop at once for a thread that is interrupted, and the interruption stays`() {
        val guard = ServerMessageGuard(Endless(frame('Z', "I".toByteArray())))
        var singles: Throwable? = null
        var blocks: Throwable? = null
        var stays = false
        val reader = Thread {
            Thread.currentThread().interrupt()
            singles = runCatching { guard.read() }.exceptionOrNull()
            blocks = runCatching { guard.read(ByteArray(8), 0, 8) }.exceptionOrNull()
            stays = Thread.currentThread().isInterrupted
        }
        reader.start()
        reader.join(10_000)

        assertTrue(singles is ReadInterruptedException, "$singles")
        assertTrue(blocks is ReadInterruptedException, "$blocks")
        assertTrue(stays, "the interruption was swallowed")
    }

    private fun request(code: Int, vararg more: Byte) = frame('R', byteArrayOf(0, 0, 0, code.toByte()) + more)

    private val md5 = request(5, 1, 2, 3, 4)
    private val ok = request(0)
    private val scram = listOf(
        frame('R', byteArrayOf(0, 0, 0, 10) + "SCRAM-SHA-256\u0000\u0000".toByteArray()),
        frame('R', byteArrayOf(0, 0, 0, 11) + "r=abc,s=def,i=4096".toByteArray()),
        frame('R', byteArrayOf(0, 0, 0, 12) + "v=ghi".toByteArray()),
        ok,
    )

    /** The driver answers every request it gets, so a server that repeats one makes it send a proof of the password each time. */
    @Test
    fun `an honest sign in has two requests with MD5 and four with SCRAM, and the limit leaves room`() {
        assertTrue(scram.size < MAX_AUTHENTICATION_MESSAGES && 2 < MAX_AUTHENTICATION_MESSAGES)
        val honest = scram.fold(ByteArray(0), ByteArray::plus) + ready
        assertContentEquals(honest, guarding(honest).readAllBytes())
        val withMd5 = md5 + ok + ready
        assertContentEquals(withMd5, guarding(withMd5).readAllBytes())
    }

    @Test
    fun `a server that repeats its request for a password is refused after the limit, however many it sends`() {
        val within = times(md5, MAX_AUTHENTICATION_MESSAGES)
        assertContentEquals(within, guarding(within).readAllBytes())
        assertFailsWith<UnexpectedMessageException> { guarding(within + md5).readAllBytes() }
        val flood = times(md5, 100_000)
        val input = ByteArrayInputStream(flood)
        assertFailsWith<UnexpectedMessageException> { ServerMessageGuard(input).readAllBytes() }
        assertTrue(input.available() > flood.size - 64 * 1024, "${input.available()} bytes of ${flood.size} left")
    }

    /** Signing in happens once: a `Z` is no new start for them, as it is for the results of a statement. */
    @Test
    fun `a ready does not start the count of requests again`() {
        val some = times(md5, MAX_AUTHENTICATION_MESSAGES / 2) + ready
        assertContentEquals(some + some, guarding(some + some).readAllBytes())
        assertFailsWith<UnexpectedMessageException> { guarding(some + some + md5).readAllBytes() }
    }
}
