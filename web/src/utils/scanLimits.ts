/** One of the two limits a Redis import is held to, as the form has it: what is sent, and whether what stands in the field can be. */
interface ScanLimit {
  valid: boolean;
  /** Null where the field is empty or says what the server does anyway, so that the connection keeps following the default. */
  send: number | null;
}

/** An empty field is the default; a number is a whole number from 1 to [max]; anything else is not a limit. */
export function scanLimit(value: number | string, max: number, standard: number): ScanLimit {
  if (value === "") return { valid: true, send: null };
  if (typeof value !== "number" || !Number.isInteger(value) || value < 1 || value > max) return { valid: false, send: null };
  return { valid: true, send: value === standard ? null : value };
}

/** What the form starts with: the server says the default where none was set, which is as good as an empty field. */
export function scanLimitStart(stored: number | null | undefined, standard: number): number | string {
  return stored === null || stored === undefined || stored === standard ? "" : stored;
}
