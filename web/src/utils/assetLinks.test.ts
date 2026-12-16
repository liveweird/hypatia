import { describe, expect, test } from "vitest";
import { asset, column, link, ref } from "../test/assetFixtures";
import { assetPlace } from "./assetPlace";
import { LINK_RELATIONS, linkOfRelation, relationOf, startsAt } from "./assetLinks";

describe("link relations", () => {
  test("every relation maps back to the kind and direction it came from", () => {
    for (const relation of LINK_RELATIONS) {
      const { kind, outgoing } = linkOfRelation(relation);
      expect(relationOf(kind, outgoing)).toBe(relation);
    }
  });

  test("a table owns the links that start at one of its columns", () => {
    const fromColumn = link({ source: ref({ id: 55, tableId: 10 }) });
    expect(startsAt(fromColumn, { id: 10 })).toBe(true);
    expect(startsAt(fromColumn, { id: 11 })).toBe(false);
  });
});

describe("assetPlace", () => {
  test("names the levels above, outermost first", () => {
    expect(assetPlace(asset({ kind: "DATABASE" }))).toBe("");
    expect(assetPlace(asset({ kind: "SCHEMA" }))).toBe("billing");
    expect(assetPlace(asset())).toBe("billing / public");
    expect(assetPlace(column())).toBe("billing / public / invoices");
  });

  test("skips a level the engine does not have", () => {
    expect(assetPlace(column({ schemaName: null }))).toBe("billing / invoices");
  });
});
