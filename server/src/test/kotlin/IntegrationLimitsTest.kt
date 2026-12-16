package ch.nokillswit.integration

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IntegrationLimitsTest {
    @Test
    fun `admission has no queue and releases exactly once`() {
        val limits = IntegrationLimits(concurrentRequests = 1)
        val lease = assertNotNull(limits.tryAcquire())
        assertNull(limits.tryAcquire())
        lease.close()
        lease.close()
        assertNotNull(limits.tryAcquire())
    }

    @Test
    fun `per-client windows reset and bucket storage remains bounded`() {
        var now = 1_000L
        val limits = IntegrationLimits(nowMillis = { now }, requestsPerMinute = 2, bucketCapacity = 2)
        assertTrue(limits.allow(1u))
        assertTrue(limits.allow(1u))
        assertFalse(limits.allow(1u))
        now += 60_000
        assertTrue(limits.allow(1u))
        assertTrue(limits.allow(2u))
        assertTrue(limits.allow(3u))
        assertEquals(2, limits.bucketCount())
    }

    @Test
    fun `retry-after is the whole seconds left in the client's window, between 1 and 60`() {
        var now = 1_000L
        val limits = IntegrationLimits(nowMillis = { now }, requestsPerMinute = 1)
        assertEquals(1, limits.retryAfterSeconds(7u), "a client with no window may retry at once")
        assertTrue(limits.allow(7u))
        assertEquals(60, limits.retryAfterSeconds(7u))
        now += 1_500
        assertEquals(59, limits.retryAfterSeconds(7u), "58.5 s left rounds UP to whole seconds")
        now += 58_400
        assertEquals(1, limits.retryAfterSeconds(7u))
        now += 5_000
        assertEquals(1, limits.retryAfterSeconds(7u), "a window already over never answers zero or less")
    }

    @Test
    fun `utf8Size counts bytes, not characters`() {
        assertEquals(2, "é".utf8Size())
        assertEquals(3, "abc".utf8Size())
    }
}
