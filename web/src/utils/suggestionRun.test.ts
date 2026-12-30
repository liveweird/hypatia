import { describe, expect, test } from "vitest";
import { batchesOf, summarizeRun } from "./suggestionRun";
import { ownerRef, ref } from "../test/assetFixtures";
import { referenceSuggestion, suggestedReference, suggestion } from "../test/suggestionFixtures";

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
      ownerChanging: [],
      ownerTogether: [],
      ownerDiffering: [],
    });
  });

  test("names the rows an approval sends that can change an owner", () => {
    const reference = suggestedReference({ ownerEffect: { toadieOwnerNow: null, toadieOwnerThen: ownerRef() } });
    const rows = [
      referenceSuggestion({ id: 1, reference }),
      referenceSuggestion({ id: 2, reference, condition: "RIVAL" }),
      referenceSuggestion({ id: 3 }),
      suggestion({ id: 4 }),
    ];
    expect(summarizeRun(rows, () => true).ownerChanging.map((row) => row.id)).toEqual([1]);
  });

  test("names the rows an approval sends that set an owner other than Toadie's", () => {
    const current = { text: null, origin: null, owner: null, transformation: null, toadieOwner: ownerRef({ id: 4 }) };
    const differing = { kind: "OWNER" as const, text: null, owner: ownerRef(), current };
    const rows = [suggestion({ id: 1, ...differing }), suggestion({ id: 2, ...differing, condition: "CHANGED_SINCE" })];
    expect(summarizeRun(rows, () => true).ownerDiffering.map(({ row }) => row.id)).toEqual([1]);
  });

  test("compares a suggested owner with the one Toadie will name after the references sent with it", () => {
    const asset = ref({ id: 7, kind: "TABLE" });
    const now = ownerRef({ id: 4 });
    const current = { text: null, origin: null, owner: null, transformation: null, toadieOwner: now };
    const reference = suggestedReference({ ownerEffect: { toadieOwnerNow: now, toadieOwnerThen: ownerRef() } });
    const owner = suggestion({ id: 1, asset, kind: "OWNER", text: null, owner: ownerRef(), current });
    const summary = (other: Partial<typeof owner>) =>
      summarizeRun([owner, referenceSuggestion({ id: 2, asset, reference, ...other })], () => true).ownerDiffering;
    expect(summary({})).toEqual([]);
    // a reference that the approval does not send leaves the comparison with what Toadie names now
    expect(summary({ condition: "RIVAL" })).toEqual([{ row: owner, toadie: "NOW" }]);
  });

  test("names the assets several of the rows an approval sends are about the owner of", () => {
    const rows = [
      referenceSuggestion({ id: 1, action: "REMOVE" }),
      referenceSuggestion({ id: 2 }),
      referenceSuggestion({ id: 3, condition: "RIVAL" }),
    ];
    expect(summarizeRun(rows, () => true).ownerTogether.map(({ count }) => count)).toEqual([2]);
    expect(summarizeRun(rows.slice(1), () => true).ownerTogether).toEqual([]);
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
