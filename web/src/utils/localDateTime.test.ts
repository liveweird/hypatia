import { afterEach, describe, expect, test, vi } from "vitest";
import { browserZone, datetimeLocalToEpoch, epochToDatetimeLocal, sameZone, skippedLocalTime, zoneKnown, zoneLabel } from "./localDateTime";

describe("the value of a datetime-local input", () => {
  test("goes round, to the minute, in whatever zone the tests run in", () => {
    const ms = new Date(2027, 2, 26, 3, 0).getTime();
    expect(epochToDatetimeLocal(ms)).toBe("2027-03-26T03:00");
    expect(datetimeLocalToEpoch("2027-03-26T03:00")).toBe(ms);
    expect(datetimeLocalToEpoch(epochToDatetimeLocal(ms + 59_999))).toBe(ms);
  });

  test("is empty for nothing, and nothing for what is not a date", () => {
    expect(epochToDatetimeLocal(null)).toBe("");
    expect(epochToDatetimeLocal(undefined)).toBe("");
    expect(datetimeLocalToEpoch("")).toBeNull();
    expect(datetimeLocalToEpoch("not a date")).toBeNull();
  });
});

describe("a zone in words", () => {
  test("names the zone as it is at that moment, with its IANA name", () => {
    const winter = Date.UTC(2027, 0, 15, 12);
    const summer = Date.UTC(2027, 6, 15, 12);
    expect(zoneLabel("Europe/Warsaw", "en", winter)).toBe("Central European Standard Time (Europe/Warsaw)");
    expect(zoneLabel("Europe/Warsaw", "en", summer)).toBe("Central European Summer Time (Europe/Warsaw)");
    expect(zoneLabel("Europe/Warsaw", "pl", summer)).toMatch(/\(Europe\/Warsaw\)$/);
  });

  test("falls back to the name when there are no words for it", () => {
    expect(zoneLabel("Mars/Olympus", "en", 0)).toBe("Mars/Olympus");
  });

  test("the zone of the browser is one the engine knows", () => {
    expect(zoneLabel(browserZone(), "en", Date.now())).toContain(browserZone());
  });
});

describe("names of one clock", () => {
  test("are the same zone, and what the browser does not know only itself", () => {
    expect(sameZone("Asia/Calcutta", "Asia/Kolkata")).toBe(true);
    expect(sameZone("UTC", "Etc/UTC")).toBe(true);
    expect(sameZone("Europe/Warsaw", "UTC")).toBe(false);
    expect(sameZone("Mars/Olympus", "Mars/Olympus")).toBe(true);
    expect(sameZone("Mars/Olympus", "UTC")).toBe(false);
    expect(zoneKnown("Europe/Warsaw")).toBe(true);
    expect(zoneKnown("Mars/Olympus")).toBe(false);
  });
});

describe("a time the clocks skip", () => {
  afterEach(() => vi.unstubAllEnvs());

  test("lands where the browser puts it, which the form says", () => {
    vi.stubEnv("TZ", "Europe/Warsaw");
    expect(skippedLocalTime("2027-03-28T02:30")).toBe("03:30");
    expect(skippedLocalTime("2027-03-28T03:30")).toBeNull();
    expect(skippedLocalTime("2027-03-27T02:30")).toBeNull();
    expect(skippedLocalTime("")).toBeNull();
  });

  test("is not one the clocks repeat, which is the first pass", () => {
    vi.stubEnv("TZ", "Europe/Warsaw");
    expect(skippedLocalTime("2027-10-31T02:30")).toBeNull();
    const first = datetimeLocalToEpoch("2027-10-31T02:30");
    expect(new Date(first!).toISOString()).toBe("2027-10-31T00:30:00.000Z");
  });
});
