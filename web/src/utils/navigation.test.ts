import { describe, expect, test } from "vitest";
import { ACCOUNT_NAV, activeNavPath, sectionsFor } from "./navigation";

describe("sectionsFor", () => {
  test("a regular session sees the catalog and no administration", () => {
    const sections = sectionsFor(false);
    expect(sections.map((s) => s.label)).toEqual(["appShell.section.catalog"]);
    expect(sections[0].items.map((l) => l.to)).toEqual([
      "/",
      "/databases",
      "/explorer",
      "/tables",
      "/columns",
      "/graph",
      "/lineage",
      "/results-to-check",
      "/query",
      "/duplicates",
      "/suggestions",
    ]);
  });

  test("where Toadie is read, the owners to decide are offered to everybody", () => {
    const paths = sectionsFor(false, true)[0].items.map((leaf) => leaf.to);
    expect(paths.slice(paths.indexOf("/results-to-check"), paths.indexOf("/query"))).toEqual(["/results-to-check", "/owner-questions"]);
    expect(sectionsFor(true).flatMap((section) => section.items.map((leaf) => leaf.to))).not.toContain("/owner-questions");
  });

  test("the leaves of what waits for a decision carry its count, no other leaf carries one", () => {
    const badged = (toadieRead: boolean) =>
      sectionsFor(true, toadieRead)
        .flatMap((s) => s.items)
        .filter((leaf) => leaf.badge)
        .map((leaf) => [leaf.to, leaf.badge]);
    expect(badged(true)).toEqual([
      ["/owner-questions", "openOwnerQuestions"],
      ["/suggestions", "pendingSuggestions"],
    ]);
    expect(badged(false)).toEqual([["/suggestions", "pendingSuggestions"]]);
  });

  test("an admin session also gets the Administration section", () => {
    const sections = sectionsFor(true);
    expect(sections.map((s) => s.label)).toEqual(["appShell.section.catalog", "appShell.section.administration"]);
    expect(sections[1].items.map((l) => l.to)).toEqual([
      "/classifications",
      "/owners",
      "/users",
      "/feature-flags",
      "/integration-clients",
      "/settings",
    ]);
  });

  test("the account leaves never sit in a section", () => {
    const sectionPaths = sectionsFor(true).flatMap((s) => s.items.map((l) => l.to));
    for (const leaf of ACCOUNT_NAV) expect(sectionPaths).not.toContain(leaf.to);
    expect(ACCOUNT_NAV.map((l) => l.to)).toEqual(["/change-password", "/changelog"]);
  });
});

describe("activeNavPath", () => {
  const leaves = sectionsFor(true).flatMap((s) => s.items);

  test("resolves a sub-path to its leaf", () => {
    expect(activeNavPath("/users/new", leaves)).toBe("/users");
    expect(activeNavPath("/users/3/features", leaves)).toBe("/users");
    expect(activeNavPath("/feature-flags", leaves)).toBe("/feature-flags");
  });

  test("a path that only shares a prefix with a leaf never matches it", () => {
    expect(activeNavPath("/users-archive", leaves)).toBeNull();
  });

  test("the overview leaf matches only /, never every path below it", () => {
    expect(activeNavPath("/", leaves)).toBe("/");
    expect(activeNavPath("/databases/3", leaves)).toBe("/databases");
    expect(activeNavPath("/nowhere", leaves)).toBeNull();
  });
});
