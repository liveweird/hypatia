package ch.nokillswit

import ch.nokillswit.catalog.ImportScheduleRequest
import ch.nokillswit.catalog.ImportTimes
import ch.nokillswit.catalog.StoredImportTimes
import ch.nokillswit.catalog.importTimeAfter
import ch.nokillswit.catalog.isImportTime
import ch.nokillswit.catalog.knownImportZone
import ch.nokillswit.catalog.plannedImportTimes
import ch.nokillswit.catalog.requireImportStart
import ch.nokillswit.catalog.requireImportZone
import ch.nokillswit.catalog.sameImportZone
import io.ktor.server.plugins.BadRequestException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

private const val HOUR = 3_600_000L
private const val DAY = 24 * HOUR
private val UTC = ZoneId.of("UTC")
private val WARSAW = ZoneId.of("Europe/Warsaw")

/** The times of a schedule by the wall clock of a zone, without a database: the arithmetic `DatabaseService` relies on. */
class ImportTimesTest {
    private fun at(local: String, zone: ZoneId) = LocalDateTime.parse(local).atZone(zone).toInstant().toEpochMilli()

    private fun show(millis: Long, zone: ZoneId) = Instant.ofEpochMilli(millis).atZone(zone).toOffsetDateTime().toString()

    /** [count] times after the start, each the first after the one before. */
    private fun walk(start: String, everyHours: Int, zone: ZoneId, count: Int): List<String> {
        val anchor = at(start, zone)
        val times = generateSequence(anchor) { importTimeAfter(anchor, everyHours, zone, it) }.take(count + 1).toList()
        return times.map { show(it, zone) }
    }

    /** The slow way: every step from the start. */
    private fun brute(anchor: Long, everyHours: Int, zone: ZoneId, after: Long): Long {
        val start = LocalDateTime.ofInstant(Instant.ofEpochMilli(anchor), zone)
        return generateSequence(0L) { it + 1 }
            .map { if (it == 0L) anchor else maxOf(anchor, start.plusHours(it * everyHours).atZone(zone).toInstant().toEpochMilli()) }
            .first { it > after }
    }

    @Test
    fun `a time of day stays where it is over the clock changes of Warsaw`() {
        assertEquals(
            listOf(
                "2027-03-26T03:00+01:00", "2027-03-27T03:00+01:00", "2027-03-28T03:00+02:00", "2027-03-29T03:00+02:00",
            ),
            walk("2027-03-26T03:00", 24, WARSAW, 3),
            "03:00 stays 03:00 although the day in between has 23 hours",
        )
        assertEquals(
            listOf("2027-10-29T03:00+02:00", "2027-10-30T03:00+02:00", "2027-10-31T03:00+01:00", "2027-11-01T03:00+01:00"),
            walk("2027-10-29T03:00", 24, WARSAW, 3),
            "and in autumn, with 25",
        )
    }

    @Test
    fun `a time the clocks skip runs when they have moved on, and the day after at its own time`() {
        assertEquals(
            listOf("2027-03-26T02:30+01:00", "2027-03-27T02:30+01:00", "2027-03-28T03:30+02:00", "2027-03-29T02:30+02:00"),
            walk("2027-03-26T02:30", 24, WARSAW, 3),
        )
    }

    @Test
    fun `a time the clocks repeat runs once`() {
        assertEquals(
            listOf("2027-10-29T02:30+02:00", "2027-10-30T02:30+02:00", "2027-10-31T02:30+02:00", "2027-11-01T02:30+01:00"),
            walk("2027-10-29T02:30", 24, WARSAW, 3),
        )
    }

    @Test
    fun `an hourly schedule steps over the hour that is skipped and waits two over the one that is repeated`() {
        assertEquals(
            listOf("2027-03-28T00:00+01:00", "2027-03-28T01:00+01:00", "2027-03-28T03:00+02:00", "2027-03-28T04:00+02:00"),
            walk("2027-03-28T00:00", 1, WARSAW, 3),
        )
        assertEquals(
            listOf("2027-10-31T00:00+02:00", "2027-10-31T01:00+02:00", "2027-10-31T02:00+02:00", "2027-10-31T03:00+01:00"),
            walk("2027-10-31T00:00", 1, WARSAW, 3),
            "02:00 is the first of the two, so there are two real hours to 03:00",
        )
    }

    @Test
    fun `a week keeps its weekday and an interval that is not a day steps by the wall clock`() {
        assertEquals(
            listOf("2027-03-21T03:00+01:00", "2027-03-28T03:00+02:00", "2027-04-04T03:00+02:00"),
            walk("2027-03-21T03:00", 168, WARSAW, 2),
        )
        assertEquals(
            listOf("2027-03-27T15:00+01:00", "2027-03-27T21:00+01:00", "2027-03-28T03:00+02:00", "2027-03-28T09:00+02:00"),
            walk("2027-03-27T15:00", 6, WARSAW, 3),
        )
    }

    @Test
    fun `in UTC the steps are the same number of milliseconds as the schedules that were made before zones`() {
        val anchor = at("2027-03-27T14:37:21.123", UTC)
        assertEquals(anchor + 6 * HOUR, importTimeAfter(anchor, 6, UTC, anchor))
        assertEquals(anchor + 12 * HOUR, importTimeAfter(anchor, 6, UTC, anchor + 6 * HOUR))
        assertEquals(anchor + 12 * HOUR, importTimeAfter(anchor, 6, UTC, anchor + 12 * HOUR - 1))
    }

    @Test
    fun `before its start a schedule has the start as its first time`() {
        val anchor = at("2027-06-01T03:00", WARSAW)
        assertEquals(anchor, importTimeAfter(anchor, 24, WARSAW, anchor - 5_000_000))
        assertEquals(anchor, importTimeAfter(anchor, 24, WARSAW, Long.MIN_VALUE))
    }

    @Test
    fun `a start in the second half of a repeated hour is one of its own times, and nothing comes before it`() {
        val anchor = ZonedDateTime.of(2027, 10, 31, 2, 30, 0, 0, WARSAW).withLaterOffsetAtOverlap().toInstant().toEpochMilli()
        assertEquals("2027-10-31T02:30+01:00", show(anchor, WARSAW))
        assertTrue(isImportTime(anchor, 24, WARSAW, anchor))
        assertEquals(anchor, importTimeAfter(anchor, 24, WARSAW, anchor - 1))
        assertEquals(anchor, importTimeAfter(anchor, 1, WARSAW, Long.MIN_VALUE))
        assertEquals("2027-11-01T02:30+01:00", show(importTimeAfter(anchor, 24, WARSAW, anchor), WARSAW))
        assertEquals("2027-10-31T03:30+01:00", show(importTimeAfter(anchor, 1, WARSAW, anchor), WARSAW))
        assertEquals(
            listOf("2027-10-31T02:30+01:00", "2027-11-01T02:30+01:00", "2027-11-02T02:30+01:00"),
            generateSequence(anchor) { importTimeAfter(anchor, 24, WARSAW, it) }.take(3).map { show(it, WARSAW) }.toList(),
        )
    }

    @Test
    fun `the day Samoa left out is stepped over`() {
        val apia = ZoneId.of("Pacific/Apia")
        assertEquals(
            listOf("2011-12-29T00:00-10:00", "2011-12-31T00:00+14:00", "2012-01-01T00:00+14:00"),
            walk("2011-12-29T00:00", 24, apia, 2),
            "30 December 2011 does not exist there",
        )
    }

    @Test
    fun `it agrees with the slow way in zones with odd changes`() {
        val random = Random(42)
        val zones = listOf(
            "Europe/Warsaw", "UTC", "America/New_York", "Australia/Lord_Howe", "Pacific/Apia", "Asia/Kathmandu", "America/St_Johns",
            "Africa/Casablanca", "Pacific/Kiritimati",
        )
        val year2009 = at("2009-01-01T00:00", UTC)
        for (name in zones) {
            val zone = ZoneId.of(name)
            repeat(500) {
                val anchor = year2009 + random.nextLong(20 * 365 * DAY)
                val everyHours = random.nextInt(1, 169)
                val after = anchor - DAY + random.nextLong(400 * DAY)
                val expected = brute(anchor, everyHours, zone, after)
                assertEquals(expected, importTimeAfter(anchor, everyHours, zone, after), "$name $anchor $everyHours $after")
            }
        }
        val apia = ZoneId.of("Pacific/Apia")
        val apiaStart = at("2011-12-28T00:00", apia)
        for (hour in 0 until 96) {
            val after = apiaStart + hour * HOUR + 1
            assertEquals(brute(apiaStart, 1, apia, after), importTimeAfter(apiaStart, 1, apia, after))
        }
    }

    @Test
    fun `a start far in the past is computed at once, whatever the interval`() {
        val now = System.currentTimeMillis()
        withinSeconds(30) {
            for (everyHours in listOf(1, 2, 24, 167, 168)) {
                for (zone in listOf(UTC, WARSAW, ZoneId.of("Pacific/Apia"))) {
                    for (anchor in listOf(Long.MIN_VALUE, -1L shl 50, 0L, at("1900-01-01T00:00", zone), now - 10_000 * DAY)) {
                        val next = importTimeAfter(anchor, everyHours, zone, now)
                        assertTrue(next > now && next <= now + (everyHours + 30) * HOUR, "$everyHours $zone $anchor: ${show(next, zone)}")
                    }
                    // The clock of the test machine is far from this, but a bad row must not be either.
                    assertTrue(importTimeAfter(0, everyHours, zone, Long.MAX_VALUE / 2) > Long.MAX_VALUE / 2)
                }
            }
        }
    }

    /** Fails when [block] has not finished in [seconds]: a step for every interval since the start would take hours, not seconds. */
    private fun withinSeconds(seconds: Long, block: () -> Unit) {
        val outcome = CompletableFuture<Unit>()
        Thread({ runCatching(block).fold({ outcome.complete(Unit) }, { outcome.completeExceptionally(it) }) }, "import-times").apply {
            isDaemon = true
            start()
        }
        try {
            outcome.get(seconds, TimeUnit.SECONDS)
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } catch (_: TimeoutException) {
            fail("not finished in $seconds s")
        }
    }

    @Test
    fun `an own time is one of the times, the start and the moved ones included`() {
        val anchor = at("2027-03-26T02:30", WARSAW)
        assertTrue(isImportTime(anchor, 24, WARSAW, anchor))
        assertTrue(isImportTime(anchor, 24, WARSAW, at("2027-03-27T02:30", WARSAW)))
        assertTrue(isImportTime(anchor, 24, WARSAW, at("2027-03-28T03:30", WARSAW)), "the one the skipped hour moved")
        assertFalse(isImportTime(anchor, 24, WARSAW, at("2027-03-28T02:30", WARSAW).plus(60_000)), "a minute off")
        assertFalse(isImportTime(anchor, 24, WARSAW, anchor - DAY), "before the start")
        assertFalse(isImportTime(anchor, 24, WARSAW, Long.MIN_VALUE))
    }

    private fun stored(everyHours: Int, anchor: Long, next: Long, zone: String = "UTC") =
        StoredImportTimes(everyHours, ImportTimes(anchor, zone, next))

    @Test
    fun `a new schedule starts one interval from now, in UTC, or where it is told`() {
        val now = at("2026-12-16T12:00", UTC)
        val plain = assertNotNull(plannedImportTimes(ImportScheduleRequest(6), null, now))
        assertEquals(Triple(now + 6 * HOUR, "UTC", now + 6 * HOUR), Triple(plain.anchor, plain.zone, plain.next))

        val start = at("2026-12-17T03:00", WARSAW)
        val told = assertNotNull(plannedImportTimes(ImportScheduleRequest(24, nextAt = start, timeZone = "Europe/Warsaw"), null, now))
        assertEquals(Triple(start, "Europe/Warsaw", start), Triple(told.anchor, told.zone, told.next))

        val past = at("2026-12-10T03:00", WARSAW)
        val started = assertNotNull(plannedImportTimes(ImportScheduleRequest(24, nextAt = past, timeZone = "Europe/Warsaw"), null, now))
        assertEquals(past, started.anchor)
        assertEquals(at("2026-12-17T03:00", WARSAW), started.next, "the first of its times that is still ahead")
    }

    @Test
    fun `a start in the past counts by the zone that was sent, over a change of the clocks`() {
        val now = at("2027-03-30T12:00", UTC)
        val start = at("2027-03-20T03:00", WARSAW)
        val planned = assertNotNull(
            plannedImportTimes(ImportScheduleRequest(24, nextAt = start, timeZone = "Europe/Warsaw"), stored(24, 0, now + HOUR), now),
        )
        assertEquals(Triple(start, "Europe/Warsaw", at("2027-03-31T03:00", WARSAW)), Triple(planned.anchor, planned.zone, planned.next))
        assertEquals("2027-03-31T03:00+02:00", show(planned.next, WARSAW))
    }

    @Test
    fun `a start later than the next import is not the start`() {
        val times = ImportTimes(anchor = 1_000, zone = "UTC", next = 500)
        assertEquals(500, times.start)
        assertEquals(500, ImportTimes(500, "UTC", 1_000).start)
        val now = 10 * HOUR
        val stored = StoredImportTimes(6, ImportTimes(anchor = 100 * DAY, zone = "UTC", next = 5 * HOUR))
        assertNull(plannedImportTimes(ImportScheduleRequest(6, nextAt = 5 * HOUR), stored, now), "the next import is no change")
        assertNotNull(plannedImportTimes(ImportScheduleRequest(6, nextAt = 6 * HOUR), stored, now), "a later time is a postponement")
    }

    @Test
    fun `what was read, sent back or left out, changes no time`() {
        val now = at("2026-12-16T12:00", UTC)
        val anchor = at("2026-12-10T03:00", WARSAW)
        val next = at("2026-12-17T03:00", WARSAW)
        val schedule = stored(24, anchor, next, "Europe/Warsaw")
        assertNull(plannedImportTimes(ImportScheduleRequest(24), schedule, now), "no time asked for")
        assertNull(plannedImportTimes(ImportScheduleRequest(24, nextAt = next), schedule, now), "the next import")
        val zoneOnly = ImportScheduleRequest(24, timeZone = "UTC")
        assertNull(plannedImportTimes(zoneOnly, schedule, now), "a zone without a time changes nothing")
        val same = ImportScheduleRequest(24, nextAt = next, timeZone = "Europe/Warsaw")
        assertNull(plannedImportTimes(same, schedule, now), "the zone it has")
        val unknown = ImportScheduleRequest(24, nextAt = next, timeZone = "Mars/Olympus")
        assertNull(plannedImportTimes(unknown, stored(24, anchor, next, "Mars/Olympus"), now), "a zone nobody knows, sent back")
        assertNull(plannedImportTimes(ImportScheduleRequest(24, nextAt = anchor), schedule, now), "its start")
        assertNull(plannedImportTimes(ImportScheduleRequest(24, nextAt = next - DAY), schedule, now), "one it had before")
        assertNull(plannedImportTimes(ImportScheduleRequest(24, mail = true), schedule, now), "mail is not a time")
    }

    @Test
    fun `a time of another kind starts the schedule anew, and a later one postpones`() {
        val now = at("2026-12-16T12:00", UTC)
        val anchor = at("2026-12-10T03:00", WARSAW)
        val next = at("2026-12-17T03:00", WARSAW)
        val schedule = stored(24, anchor, next, "Europe/Warsaw")

        val later = assertNotNull(plannedImportTimes(ImportScheduleRequest(24, nextAt = next + DAY), schedule, now))
        assertEquals(Triple(next + DAY, "Europe/Warsaw", next + DAY), Triple(later.anchor, later.zone, later.next), "a postponement")

        val off = at("2026-12-17T04:00", WARSAW)
        val moved = assertNotNull(plannedImportTimes(ImportScheduleRequest(24, nextAt = off, timeZone = "Asia/Tokyo"), schedule, now))
        assertEquals(Triple(off, "Asia/Tokyo", off), Triple(moved.anchor, moved.zone, moved.next), "off the pattern: a start, and a zone")

        val before = assertNotNull(plannedImportTimes(ImportScheduleRequest(24, nextAt = anchor - DAY), schedule, now))
        assertEquals(anchor - DAY, before.anchor, "a time before the start is not one of its times")
        assertEquals(at("2026-12-17T03:00", WARSAW), before.next)
    }

    @Test
    fun `the moment of the next import by another clock is a new start`() {
        val now = at("2026-12-16T12:00", UTC)
        val next = at("2026-12-17T03:00", UTC)
        val schedule = stored(24, at("2026-12-10T03:00", UTC), next, "UTC")
        val warsaw = ImportScheduleRequest(24, nextAt = next, timeZone = "Europe/Warsaw")
        val mine = assertNotNull(plannedImportTimes(warsaw, schedule, now))
        assertEquals(Triple(next, "Europe/Warsaw", next), Triple(mine.anchor, mine.zone, mine.next))
        val earlier = next - DAY
        val back = ImportScheduleRequest(24, nextAt = earlier, timeZone = "Europe/Warsaw")
        val before = assertNotNull(plannedImportTimes(back, schedule, now))
        assertEquals(earlier, before.anchor, "also a time that was one of its own")
        assertEquals(next, before.next, "which counts on from now")
        val etc = ImportScheduleRequest(24, nextAt = next, timeZone = "Etc/UTC")
        assertNull(plannedImportTimes(etc, schedule, now), "UTC under another name")
        assertTrue(sameImportZone("Asia/Calcutta", "Asia/Kolkata"))
        assertTrue(sameImportZone("UTC", "Etc/UTC"))
        assertFalse(sameImportZone("Europe/Warsaw", "UTC"))
        assertFalse(sameImportZone("Mars/Olympus", "UTC"))
    }

    @Test
    fun `another interval starts anew, from now or from the time that was sent`() {
        val now = at("2026-12-16T12:00", UTC)
        val next = at("2026-12-17T03:00", WARSAW)
        val schedule = stored(24, at("2026-12-10T03:00", WARSAW), next, "Europe/Warsaw")

        val fresh = assertNotNull(plannedImportTimes(ImportScheduleRequest(12), schedule, now))
        assertEquals(Triple(now + 12 * HOUR, "Europe/Warsaw", now + 12 * HOUR), Triple(fresh.anchor, fresh.zone, fresh.next))

        val sent = assertNotNull(plannedImportTimes(ImportScheduleRequest(12, nextAt = next), schedule, now))
        assertEquals(next, sent.anchor, "the same moment, but for a pattern of another interval")
    }

    @Test
    fun `a stored zone that is not known any more is neither used nor in the way`() {
        val now = at("2026-12-16T12:00", UTC)
        val next = now + 5 * HOUR
        val schedule = stored(24, now - 10 * DAY, next, "Mars/Olympus")
        assertNull(plannedImportTimes(ImportScheduleRequest(24, nextAt = next), schedule, now))
        val anew = assertNotNull(plannedImportTimes(ImportScheduleRequest(24, nextAt = next + HOUR), schedule, now))
        assertEquals("UTC", anew.zone)
        assertNull(knownImportZone("Mars/Olympus"))
        assertNull(knownImportZone(null))
        assertEquals(WARSAW, knownImportZone("Europe/Warsaw"))
    }

    @Test
    fun `a zone must be a name the server knows, and a start at most a year ahead`() {
        assertEquals(WARSAW, requireImportZone("Europe/Warsaw"))
        assertEquals(UTC, requireImportZone("UTC"))
        for (bad in listOf("", "Mars/Olympus", "+01:00", "UTC+1", "europe/warsaw", "x".repeat(65), "Europe/Warsaw ", "SystemV/AST4")) {
            val refused = assertFailsWith<BadRequestException>(bad) { requireImportZone(bad) }
            assertTrue("schedule.timeZone" in refused.message.orEmpty(), refused.message)
        }
        val now = at("2026-12-16T12:00", UTC)
        requireImportStart(now + 366 * DAY, now)
        requireImportStart(Long.MIN_VALUE, now)
        val refused = assertFailsWith<BadRequestException> { requireImportStart(now + 366 * DAY + 1, now) }
        assertTrue("schedule.nextAt" in refused.message.orEmpty(), refused.message)
    }
}
