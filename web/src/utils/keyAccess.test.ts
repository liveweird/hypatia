import { describe, expect, test } from "vitest";
import { accessBody, changesAmongSeen, NEW_KEY_ACCESS, withoutDatabases, withSees, type AccessDraft } from "./keyAccess";

const draft = (over: Partial<AccessDraft> = {}): AccessDraft => ({
  scope: "write",
  seesAll: false,
  sees: [1, 2, 3],
  changesAll: false,
  changes: [2, 3],
  ...over,
});

describe("a key's access while it is edited", () => {
  test("a new key reads, and sees and changes everything", () => {
    expect(accessBody(NEW_KEY_ACCESS)).toEqual({ scope: "read", seesAll: true, seesDatabaseIds: [], changesAll: true, changesDatabaseIds: [] });
  });

  test("a database taken off what the key sees is taken off what it changes, and does not come back with it", () => {
    const without = withSees(draft(), [1, 3]);
    expect(without.changes).toEqual([3]);
    expect(withSees(without, [1, 2, 3]).changes).toEqual([3]);
  });

  test("a database added to what the key sees does not bring back an older choice to change it", () => {
    // Seen all and changing only 3, then limited: nothing chosen to see yet, so nothing is left to change.
    const limited = draft({ sees: [], changes: [3] });
    expect(changesAmongSeen(limited)).toEqual([]);
    expect(withSees(withSees(limited, [2]), [2, 3]).changes).toEqual([]);
    // Going to the chosen ones and back without touching the list loses nothing.
    expect(accessBody({ ...limited, seesAll: true }).changesDatabaseIds).toEqual([3]);
  });

  test("changes offers and sends only what is seen", () => {
    // Chosen to change while everything was seen, and the sight then limited.
    const limited = draft({ sees: [2], changes: [2, 9] });
    expect(changesAmongSeen(limited)).toEqual([2]);
    expect(accessBody(limited).changesDatabaseIds).toEqual([2]);
    expect(changesAmongSeen({ ...limited, seesAll: true })).toEqual([2, 9]);
  });

  test("no ids go beside all, and a read key's list goes as it is", () => {
    expect(accessBody(draft({ seesAll: true, changesAll: true }))).toMatchObject({ seesDatabaseIds: [], changesDatabaseIds: [] });
    expect(accessBody(draft({ scope: "read" }))).toMatchObject({ seesDatabaseIds: [1, 2, 3], changesDatabaseIds: [2, 3] });
  });

  test("deleted databases leave both lists", () => {
    expect(withoutDatabases(draft(), new Set([2]))).toMatchObject({ sees: [1, 3], changes: [3] });
  });
});
