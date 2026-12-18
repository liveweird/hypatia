import { describe, expect, test } from "vitest";
import { scanLimit, scanLimitStart } from "./scanLimits";

describe("scanLimit", () => {
  test("an empty field is the default, and so is the default said out loud", () => {
    expect(scanLimit("", 300, 60)).toEqual({ valid: true, send: null });
    expect(scanLimit(60, 300, 60)).toEqual({ valid: true, send: null });
  });

  test("a whole number up to the bound is sent as it is", () => {
    expect(scanLimit(1, 300, 60)).toEqual({ valid: true, send: 1 });
    expect(scanLimit(300, 300, 60)).toEqual({ valid: true, send: 300 });
  });

  test.each([0, -5, 301, 1.5, "12x"])("%s is not a limit", (value) => {
    expect(scanLimit(value, 300, 60).valid).toBe(false);
  });
});

describe("scanLimitStart", () => {
  test("starts empty where the default applies and shows what an administrator set", () => {
    expect(scanLimitStart(null, 60)).toBe("");
    expect(scanLimitStart(undefined, 60)).toBe("");
    expect(scanLimitStart(60, 60)).toBe("");
    expect(scanLimitStart(120, 60)).toBe(120);
  });
});
