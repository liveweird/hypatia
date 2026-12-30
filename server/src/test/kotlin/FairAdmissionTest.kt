package ch.nokillswit

import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.integration.FairAdmission
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield

private const val OWN_STILL_RUN = "This key's other requests are still running — retry when they finish"
private const val TOO_MANY = "Too many integration requests — retry shortly"

/** Patience that no test reaches: what is asserted is that a request gets in, and in which order. */
private val PATIENT = 30.seconds

/** One busy key never keeps the others out, the keys take turns, and every way out gives the place back. */
class FairAdmissionTest {
    private fun admission(total: Int = 4, patience: Duration = PATIENT) = FairAdmission(total, perKey = 2, patience)

    /** A request of a key, which runs until it is told to finish. */
    private class Running(val job: Job, private val end: CompletableDeferred<Unit>) {
        suspend fun finish() {
            end.complete(Unit)
            job.join()
            // Whoever got the place is resumed on this same thread.
            yield()
        }
    }

    /** Starts a request, which has its place or waits for one when this returns; [started] takes [name] when it runs. */
    private fun CoroutineScope.request(on: FairAdmission, key: UInt, started: MutableList<String>, name: String): Running {
        val end = CompletableDeferred<Unit>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            on.withPlace(key) {
                started += name
                end.await()
            }
        }
        return Running(job, end)
    }

    private suspend fun FairAdmission.refusal(key: UInt) = assertFailsWith<TooManyRequestsException> { withPlace(key) { } }.message

    private suspend fun FairAdmission.assertEmpty() {
        assertEquals(0, inUse())
        assertEquals(0, keyCount(), "nothing is kept for a key that has nothing here")
        coroutineScope {
            val started = mutableListOf<String>()
            val all = listOf(1u, 1u, 2u, 2u).map { request(this@assertEmpty, it, started, "$it") }
            assertEquals(4, started.size, "every place can be taken again")
            all.forEach { it.finish() }
        }
    }

    @Test
    fun `a key has two places at most, another key still gets in, and the fifth request is refused`() = runBlocking<Unit> {
        for (patience in listOf(Duration.ZERO, 100.milliseconds)) {
            val admission = admission(patience = patience)
            val started = mutableListOf<String>()
            val busy = List(2) { request(admission, 1u, started, "busy") }
            assertEquals(OWN_STILL_RUN, admission.refusal(1u))
            assertEquals("ran", admission.withPlace(2u) { "ran" })
            val others = List(2) { request(admission, 2u, started, "other") }
            assertEquals(4, admission.inUse())
            assertEquals(TOO_MANY, admission.refusal(3u))
            assertEquals(2, admission.refusals)
            (busy + others).forEach { it.finish() }
            admission.assertEmpty()
        }
    }

    @Test
    fun `a key that sends many requests at once has them all answered, two at a time`() = runBlocking<Unit> {
        val admission = admission()
        val started = mutableListOf<String>()
        val requests = List(6) { request(admission, 1u, started, "$it") }
        for (done in 0..5) {
            assertEquals((0..minOf(done + 1, 5)).map { "$it" }, started, "in the order they came")
            requests[done].finish()
        }
        assertEquals(0, admission.refusals)
        admission.assertEmpty()
    }

    @Test
    fun `a free place goes to the key that has the fewest, though others have waited longer`() = runBlocking<Unit> {
        val admission = admission()
        val started = mutableListOf<String>()
        val a = List(4) { request(admission, 1u, started, "a$it") }
        val b = List(4) { request(admission, 2u, started, "b$it") }
        val c = request(admission, 3u, started, "c")
        assertEquals(listOf("a0", "a1", "b0", "b1"), started)
        a[0].finish()
        assertEquals("c", started.last())
        b[0].finish()
        assertEquals("a2", started.last(), "of two that have one each, the key whose last turn is longest ago")
        (a + b + c).forEach { it.finish() }
        admission.assertEmpty()
    }

    @Test
    fun `with more busy keys than places they take turns, however many requests one of them has waiting`() = runBlocking<Unit> {
        val admission = admission(total = 1)
        val started = mutableListOf<String>()
        val greedy = List(4) { request(admission, 1u, started, "greedy") }
        val others = listOf(request(admission, 2u, started, "second"), request(admission, 3u, started, "third"))
        val again = request(admission, 2u, started, "second")
        greedy[0].finish()
        others[0].finish()
        others[1].finish()
        greedy[1].finish()
        again.finish()
        greedy[2].finish()
        greedy[3].finish()
        assertEquals(listOf("greedy", "second", "third", "greedy", "second", "greedy", "greedy"), started)
        assertEquals(0, admission.keyCount())
    }

    @Test
    fun `a request that fails, is refused or is cancelled leaves nothing behind`() = runBlocking<Unit> {
        val admission = admission()
        val started = mutableListOf<String>()
        repeat(5) { assertFailsWith<IllegalStateException> { admission.withPlace(1u) { error("no") } } }
        admission.assertEmpty()

        // Cancelled while it runs, which lets the next one in.
        val held = List(3) { request(admission, 1u, started, "$it") }
        held[0].job.cancelAndJoin()
        yield()
        assertEquals(listOf("0", "1", "2"), started)
        // Cancelled while it waits: it never runs, and the place goes past it.
        val waiting = request(admission, 1u, started, "cancelled")
        waiting.job.cancelAndJoin()
        val next = request(admission, 1u, started, "next")
        held[1].finish()
        assertEquals(listOf("0", "1", "2", "next"), started)
        assertFalse("cancelled" in started)
        held[2].finish()
        next.finish()
        admission.assertEmpty()
    }

    @Test
    fun `keys that make call after call do not overtake one that goes on waiting`() = runBlocking<Unit> {
        val admission = admission(total = 1)
        val started = mutableListOf<String>()
        val patient = List(3) { request(admission, 1u, started, "patient") }
        var first = request(admission, 2u, started, "first")
        var second = request(admission, 3u, started, "second")
        patient[0].finish()
        // Each of the two has nothing here for a moment before it calls again.
        first.finish()
        first = request(admission, 2u, started, "first")
        second.finish()
        second = request(admission, 3u, started, "second")
        assertEquals(listOf("patient", "first", "second", "patient"), started)
        patient[1].finish()
        listOf(first, second, patient[2]).forEach { it.finish() }
        assertEquals(0, admission.keyCount())
    }

    /** Places are given in the very moment patience ends or a request is cancelled: none may be lost or given twice. */
    @Test
    fun `no place is lost or given twice when requests give up while places are handed out`() = runBlocking<Unit> {
        val admission = admission(patience = 2.milliseconds)
        val running = AtomicInteger()
        val ofKey = List(7) { AtomicInteger() }
        val most = AtomicInteger()
        val mostOfKey = AtomicInteger()
        val ran = AtomicInteger()
        val gaveUp = AtomicInteger()
        coroutineScope {
            repeat(3_000) { number ->
                val key = number % ofKey.size
                val job = launch(Dispatchers.Default) {
                    try {
                        admission.withPlace(key.toUInt()) {
                            try {
                                most.accumulateAndGet(running.incrementAndGet(), ::maxOf)
                                mostOfKey.accumulateAndGet(ofKey[key].incrementAndGet(), ::maxOf)
                                ran.incrementAndGet()
                                if (number % 3 == 0) delay(1) else yield()
                            } finally {
                                ofKey[key].decrementAndGet()
                                running.decrementAndGet()
                            }
                        }
                    } catch (_: TooManyRequestsException) {
                        gaveUp.incrementAndGet()
                    }
                }
                if (number % 5 == 0) launch(Dispatchers.Default) { yield(); job.cancel() }
                if (number % 50 == 0) delay(1)
            }
        }
        assertTrue(ran.get() > 0 && gaveUp.get() > 0, "both happened: ${ran.get()} ran, ${gaveUp.get()} gave up")
        assertTrue(most.get() <= 4, "${most.get()} ran at once")
        assertTrue(mostOfKey.get() <= 2, "${mostOfKey.get()} of one key ran at once")
        admission.assertEmpty()
    }
}
