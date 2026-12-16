package ch.nokillswit.catalog

import io.ktor.server.plugins.BadRequestException
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit

internal const val HOUR_MILLIS = 3_600_000L
private const val MAX_ZONE_LENGTH = 64
private const val MAX_DAYS_AHEAD = 366L
private const val DAY_MILLIS = 24 * HOUR_MILLIS

/** No zone's wall clock is further from the time that has passed, whatever its clocks did. */
private const val WALL_CLOCK_MARGIN_HOURS = 36L

/** The zone of a schedule that has none of its own, and of those that were made before schedules had one. */
internal const val DEFAULT_IMPORT_ZONE = "UTC"

/**
 * A schedule's times: [anchor] is the first, then one every `everyHours` on the wall clock of [zone], so that a time of day stays
 * where it is when the clocks change. [next] is the time the schedule waits for: the first still ahead when it was set or taken.
 */
internal class ImportTimes(val anchor: Long, val zone: String, val next: Long) {
    /** The first time. A start later than [next] was not written by this code (an older server moved the schedule): [next] counts. */
    val start: Long get() = minOf(anchor, next)
}

/** What a stored schedule keeps of its times. */
internal class StoredImportTimes(val everyHours: Int, val times: ImportTimes)

/**
 * The first time after [after] of a schedule that starts at [anchor] and repeats every [everyHours] on the wall clock of [zone].
 * A time the clocks skip happens when they have moved on; one they repeat happens the first time it comes. The first time is
 * [anchor] itself, also when it is the second time of a repeated hour, and no time lies before it.
 */
internal fun importTimeAfter(anchor: Long, everyHours: Int, zone: ZoneId, after: Long): Long {
    val start = LocalDateTime.ofInstant(Instant.ofEpochMilli(anchor), zone)
    val here = LocalDateTime.ofInstant(Instant.ofEpochMilli(after), zone)
    // Begin some steps early, however far back the start is: where the clocks change, the wall clock is ahead of or behind the
    // time that has passed.
    var steps = maxOf(0L, (ChronoUnit.HOURS.between(start, here) - WALL_CLOCK_MARGIN_HOURS) / everyHours)
    while (true) {
        val wall = start.plusHours(steps * everyHours).atZone(zone).toInstant().toEpochMilli()
        val at = if (steps == 0L) anchor else maxOf(anchor, wall)
        if (at > after) return at
        steps++
    }
}

/** Whether [at] is one of the times of the schedule, the first included. */
internal fun isImportTime(anchor: Long, everyHours: Int, zone: ZoneId, at: Long): Boolean =
    at == anchor || (at > Long.MIN_VALUE && importTimeAfter(anchor, everyHours, zone, at - 1) == at)

/** What a request may say about a zone whatever happens to it. */
internal fun requireImportZoneLength(name: String) {
    if (name.length > MAX_ZONE_LENGTH) throw BadRequestException("schedule.timeZone must be at most $MAX_ZONE_LENGTH characters")
}

/** The zone named by a request, checked where it is used: an IANA region name this JVM knows, not an offset or a `SystemV` one. */
internal fun requireImportZone(name: String): ZoneId {
    requireImportZoneLength(name)
    if (name !in ZoneId.getAvailableZoneIds() || name.startsWith("SystemV/")) {
        throw BadRequestException("schedule.timeZone must be an IANA time zone name, such as Europe/Warsaw")
    }
    return ZoneId.of(name)
}

/** The zone stored with a schedule, null when this JVM no longer knows it: a zone that is gone must not stop the other schedules. */
internal fun knownImportZone(name: String?): ZoneId? = try {
    name?.let(ZoneId::of)
} catch (_: DateTimeException) {
    null
}

/** A start in the past is a start too, but not one past a year ahead. */
internal fun requireImportStart(nextAt: Long, now: Long) {
    if (nextAt > now + MAX_DAYS_AHEAD * DAY_MILLIS) {
        throw BadRequestException("schedule.nextAt must be at most $MAX_DAYS_AHEAD days ahead")
    }
}

/** Whether two names are one clock: the same name, or two this JVM knows with the same rules (Asia/Calcutta, Asia/Kolkata). */
internal fun sameImportZone(stored: String, sent: String): Boolean {
    if (stored == sent) return true
    val a = knownImportZone(stored) ?: return false
    val b = knownImportZone(sent) ?: return false
    return a.rules == b.rules
}

/**
 * The times a saved schedule gets, null when it keeps those it has. It keeps them when the interval is the same and the request
 * asks for no time, or for the next one, or for one of its earlier times, with no other zone than the schedule's: that is what a
 * form that was read and sent back says, also after the schedule has run since. Any other time is a new start. So is a time sent
 * together with another zone, even the next import itself: the same moment, counted by another clock from now on. A zone without a
 * time changes nothing. With a new start goes its zone ([ImportScheduleRequest.timeZone], else the one the schedule had, else UTC).
 * Without a time a new schedule or a new interval starts one interval from [now].
 */
internal fun plannedImportTimes(request: ImportScheduleRequest, stored: StoredImportTimes?, now: Long): ImportTimes? {
    val storedZone = knownImportZone(stored?.times?.zone)
    if (stored != null && stored.everyHours == request.everyHours) {
        val at = request.nextAt
        val otherZone = request.timeZone != null && !sameImportZone(stored.times.zone, request.timeZone)
        val earlier = at != null && storedZone != null && at < stored.times.next &&
            isImportTime(stored.times.start, stored.everyHours, storedZone, at)
        if (at == null || (!otherZone && (at == stored.times.next || earlier))) return null
    }
    val name = request.timeZone ?: stored?.times?.zone?.takeIf { storedZone != null } ?: DEFAULT_IMPORT_ZONE
    val start = request.nextAt ?: (now + request.everyHours * HOUR_MILLIS)
    val zone = requireImportZone(name)
    return ImportTimes(start, name, if (start > now) start else importTimeAfter(start, request.everyHours, zone, now))
}
