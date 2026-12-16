// The value of an `<input type="datetime-local">` ("YYYY-MM-DDTHH:mm", in the browser's own zone) and back, and words for a zone.
// Ported from Lettuce (`utils/datetime.ts`); there is no date library on purpose (see `relativeTime.ts`).

/** Epoch milliseconds as the value of a `datetime-local` input, in the zone of the browser; an empty text for none. */
export function epochToDatetimeLocal(ms: number | null | undefined): string {
  if (ms === null || ms === undefined) return "";
  const date = new Date(ms);
  const pad = (n: number) => String(n).padStart(2, "0");
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(date.getHours())}:${pad(date.getMinutes())}`;
}

/** The value of a `datetime-local` input as epoch milliseconds; null when it is empty or not a date. */
export function datetimeLocalToEpoch(value: string): number | null {
  if (value === "") return null;
  const ms = new Date(value).getTime();
  return Number.isNaN(ms) ? null : ms;
}

/** The IANA name of the zone this browser is in. */
export function browserZone(): string {
  return Intl.DateTimeFormat().resolvedOptions().timeZone;
}

/**
 * A zone in words, as it is named at the moment [at]: "Central European Summer Time (Europe/Warsaw)". An unknown zone, or an engine
 * without names, gives the IANA name alone.
 */
export function zoneLabel(zone: string, locale: string, at: number): string {
  try {
    const parts = new Intl.DateTimeFormat(locale, { timeZone: zone, timeZoneName: "long" }).formatToParts(at);
    const words = parts.find((part) => part.type === "timeZoneName")?.value;
    return words === undefined || words === zone ? zone : `${words} (${zone})`;
  } catch {
    return zone;
  }
}

/** The zone as the engine names it, so that two names of one clock agree (Asia/Calcutta, Asia/Kolkata; UTC, Etc/UTC); null when unknown. */
function canonicalZone(zone: string): string | null {
  try {
    return new Intl.DateTimeFormat("en", { timeZone: zone }).resolvedOptions().timeZone;
  } catch {
    return null;
  }
}

/** Whether this browser knows the zone. */
export function zoneKnown(zone: string): boolean {
  return canonicalZone(zone) !== null;
}

/** Whether two names are one clock; names the browser does not know are the same only when they are the same text. */
export function sameZone(a: string, b: string): boolean {
  if (a === b) return true;
  const first = canonicalZone(a);
  return first !== null && first === canonicalZone(b);
}

/**
 * The time of day a `datetime-local` value really gets when the browser's clocks skip it ("02:30" on the night they go from 02:00 to
 * 03:00 is 03:30), null when the value exists. A time the clocks repeat is the first pass, as `datetimeLocalToEpoch` takes it.
 */
export function skippedLocalTime(value: string): string | null {
  const ms = datetimeLocalToEpoch(value);
  if (ms === null) return null;
  const actual = epochToDatetimeLocal(ms);
  return actual === value ? null : actual.slice("YYYY-MM-DDT".length);
}
