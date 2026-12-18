package ch.nokillswit

import ch.nokillswit.connectors.RedisScan
import ch.nokillswit.connectors.RespFailure
import ch.nokillswit.connectors.RespLimits
import ch.nokillswit.connectors.RespList
import ch.nokillswit.connectors.RespOversized
import ch.nokillswit.connectors.RespReader
import ch.nokillswit.connectors.RespText
import ch.nokillswit.connectors.RespViolation
import ch.nokillswit.sync.IMPORT_TIMEOUT
import java.io.ByteArrayInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The reader of replies (`connectors/RedisProtocol.kt`) on its own: what its limits do, without a socket. */
class RedisProtocolTest {
    private fun reader(text: String, beforeRead: () -> Unit = {}) = RespReader(ByteArrayInputStream(text.toByteArray()), beforeRead)

    private val small = RespLimits(maxBulk = 16, maxItems = 4)

    @Test
    fun `the deadline is looked at before every byte, not before every reply`() {
        var looks = 0
        assertEquals("OK", (reader("+OK\r\n") { looks++ }.read(small) as RespText).text)
        assertTrue(looks >= "+OK\r\n".length, "$looks looks for ${"+OK\r\n".length} bytes")
        // A line that goes on a byte at a time past the deadline is stopped in the middle of the line.
        var left = 3
        assertFailsWith<IllegalStateException> { reader("+" + "a".repeat(100) + "\r\n") { check(left-- > 0) }.read(small) }
    }

    @Test
    fun `an error of any length has its code, and an ordinary line over its limit is a violation`() {
        val failure = reader("-WRONGPASS " + "x".repeat(100_000) + "\r\n").read(small)
        assertEquals("WRONGPASS", assertIs<RespFailure>(failure).code)
        assertFailsWith<RespViolation> { reader("+" + "x".repeat(100_000) + "\r\n").read(small) }
    }

    @Test
    fun `a list over the limit is read past where it may be, and is a violation where it may not`() {
        val long = "*6\r\n" + "\$1\r\na\r\n".repeat(6)
        assertFailsWith<RespViolation> { reader(long).read(small) }
        val skipping = RespLimits(maxBulk = 16, maxItems = 4, skipLong = true)
        val reader = reader(long + "+NEXT\r\n")
        assertIs<RespOversized>(reader.read(skipping))
        // What follows it is read from where it ends.
        assertEquals("NEXT", assertIs<RespText>(reader.read(skipping)).text)
        assertIs<RespList>(reader("*1\r\n\$1\r\na\r\n").read(skipping))
    }

    @Test
    fun `the longest import that can be set is held to a time under the one that the import service gives it`() {
        val hard = RedisScan.hardSeconds(RedisScan.MAX_SECONDS)
        assertTrue(hard < IMPORT_TIMEOUT.inWholeSeconds, "$hard seconds against ${IMPORT_TIMEOUT.inWholeSeconds}")
        assertEquals(RedisScan.MAX_FIELD_SECONDS, RedisScan.fieldSeconds(RedisScan.MAX_SECONDS))
        assertEquals(10, RedisScan.fieldSeconds(10))
    }
}
