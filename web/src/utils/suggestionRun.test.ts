import { describe, expect, test } from "vitest";
import { batchesOf, summarizeRun } from "./suggestionRun";
import { suggestion } from "../test/suggestionFixtures";

const LONG = `${"A long explanation of the column. ".repeat(12)}The end.`;

describe("batchesOf", () => {
  test("cuts rows into batches of at most 500, in order", () => {
    const ids = Array.from({ length: 1203 }, (_, index) => index);
    const batches = batchesOf(ids);
    expect(batches.map((batch) => batch.length)).toEqual([500, 500, 203]);
    expect(batches.flat()).toEqual(ids);
  });

  test("an exact multiple leaves no empty batch, and nothing makes none", () => {
    expect(batchesOf(Array.from({ length: 1000 }, (_, index) => index)).map((batch) => batch.length)).toEqual([500, 500]);
    expect(batchesOf([])).toEqual([]);
  });
});

describe("summarizeRun", () => {
  test("counts the kinds that are there, and splits ready from what needs a closer look", () => {
    const rows = [
      suggestion({ id: 1 }),
      suggestion({ id: 2, kind: "ORIGIN", action: "SET", text: null }),
      suggestion({ id: 3, condition: "ALREADY_SO" }),
      suggestion({ id: 4, condition: "RIVAL" }),
      suggestion({ id: 5, condition: "CHANGED_SINCE" }),
    ];
    expect(summarizeRun(rows, () => true)).toEqual({
      byKind: [
        ["DESCRIPTION", 4],
        ["ORIGIN", 1],
      ],
      ready: 3,
      needsLook: 2,
      unread: 0,
    });
  });

  test("a long text nobody opened counts only among the rows an approval sends", () => {
    const rows = [
      suggestion({ id: 1, text: LONG }),
      suggestion({ id: 2, text: LONG }),
      suggestion({ id: 3, text: LONG, condition: "RIVAL" }),
      suggestion({ id: 4, text: "Short." }),
    ];
    expect(summarizeRun(rows, (row) => row.id === 2).unread).toBe(1);
    expect(summarizeRun(rows, () => false).unread).toBe(2);
  });
});
