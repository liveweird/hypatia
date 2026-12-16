import { useState } from "react";
import type { Database, DatabaseRequest } from "../api/databases";
import { browserZone, datetimeLocalToEpoch, epochToDatetimeLocal, skippedLocalTime } from "../utils/localDateTime";

const HOUR_MS = 3_600_000;
const MINUTE_MS = 60_000;
// The server takes a start at most 366 days ahead; a day less leaves room for the time the form stays open.
const MAX_AHEAD_MS = 365 * 24 * HOUR_MS;

export type Schedule = NonNullable<NonNullable<DatabaseRequest["connection"]>["schedule"]>;
export type StoredSchedule = NonNullable<Database["connection"]>["schedule"];

/** What the field of the next import shows and what that means for the request. */
export interface NextImport {
  /** The `datetime-local` value, in the zone of the browser. */
  text: string;
  /** The moment it stands for, null when it is no date. */
  at: number | null;
  /** The moment its zone is named at: [at], or when the interval was last picked. */
  zoneAt: number;
  /** The latest value the field takes: a year after the interval was picked. */
  max: string;
  /** Whether the request carries it: a person edited it, or the schedule is new, or the interval changed, or they chose their zone. */
  sent: boolean;
  /** When a person typed a time the clocks skip: the time it gets. */
  skippedTo: string | null;
  problem: "invalid" | "tooFar" | null;
}

/** The first import of a schedule that has none yet, or of a new interval: one interval from [from], to the minute. */
function suggestedNext(from: number, everyHours: number): number {
  return Math.ceil((from + everyHours * HOUR_MS) / MINUTE_MS) * MINUTE_MS;
}

interface Edits {
  /** What a person typed; null until they do, so that the stored time goes back untouched. */
  typed: string | null;
  /** They asked for the schedule to follow their zone, with the time it has. */
  followMine: boolean;
  /** When the interval was last picked: a time that is suggested counts from then. */
  pickedAt: number;
}

function nextImportOf(schedule: Schedule | null, stored: StoredSchedule, edits: Edits): NextImport | null {
  if (schedule === null) return null;
  const { typed, followMine, pickedAt } = edits;
  const intervalChanged = stored === null || stored.everyHours !== schedule.everyHours;
  const text = typed ?? epochToDatetimeLocal(intervalChanged ? suggestedNext(pickedAt, schedule.everyHours) : stored.nextAt);
  // What is shown goes as shown; the stored time goes back to the millisecond.
  const at = typed === null && !intervalChanged ? stored.nextAt : datetimeLocalToEpoch(text);
  const sent = typed !== null || intervalChanged || followMine;
  const problem = !sent ? null : at === null ? "invalid" : at - pickedAt > MAX_AHEAD_MS ? "tooFar" : null;
  return {
    text,
    at,
    zoneAt: at ?? pickedAt,
    max: epochToDatetimeLocal(pickedAt + MAX_AHEAD_MS),
    sent,
    skippedTo: typed === null ? null : skippedLocalTime(typed),
    problem,
  };
}

/** The interval, the mail and the time of the next import: what a person did to each, and what that makes of the request. */
export function useScheduleFields(stored: StoredSchedule) {
  const [schedule, setSchedule] = useState<Schedule | null>(stored ? { everyHours: stored.everyHours, mail: stored.mail } : null);
  const [typed, setTyped] = useState<string | null>(null);
  const [followMine, setFollowMine] = useState(false);
  const [pickedAt, setPickedAt] = useState(() => Date.now());
  const next = nextImportOf(schedule, stored, { typed, followMine, pickedAt });
  return {
    schedule,
    next,
    change(wanted: Schedule | null) {
      if (wanted?.everyHours !== schedule?.everyHours) setPickedAt(Date.now());
      setSchedule(wanted);
    },
    type: setTyped,
    followMine: () => setFollowMine(true),
    /** The schedule as the request carries it. The time and its zone go only when they are meant: the server keeps those of a schedule that comes back as it was read. */
    body(): Schedule | null {
      if (schedule === null || next === null || !next.sent || next.at === null) return schedule;
      return { ...schedule, nextAt: next.at, timeZone: browserZone() };
    },
    valid: next?.problem == null,
  };
}

