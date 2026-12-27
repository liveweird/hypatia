import { describe, expect, test } from "vitest";
import { LINEAGE_FIELDS } from "./filterFields";
import { buildSearch, paramsOf, readAddress, resolveValues } from "./viewAddress";

// Source scan (the markdownSources.test.ts idiom). Home and every list page load `filterFields.ts`, so what it imports is in their
// download: the layout library of the graph and the canvas must not be reachable from it.
const SOURCES = import.meta.glob("../**/*.{ts,tsx}", { eager: true, query: "?raw", import: "default" }) as Record<string, string>;
const FILES = new Map(Object.entries(SOURCES).map(([key, text]) => [new URL(key, "file:///src/utils/").pathname, text]));

/** An import or re-export of types only, which is gone in what is built. */
const TYPES_ONLY = /^(?:import|export)\s+type\b[^;]*;/gm;
/** What any other import or re-export names (group 1). */
const RUNTIME_IMPORT = /^(?:import|export)\s(?:[^;"'=()]*?\sfrom\s)?\s*["']([^"']+)["']/gm;

/** The packages that loading a source file of the app loads, through everything it imports. */
function packagesOf(entry: string): Set<string> {
  const packages = new Set<string>();
  const seen = new Set([entry]);
  for (const path of seen) {
    const text = FILES.get(path);
    if (text === undefined) throw new Error(`no source for ${path}`);
    for (const [, name = ""] of text.replace(TYPES_ONLY, "").matchAll(RUNTIME_IMPORT)) {
      if (!name.startsWith(".")) {
        packages.add(name);
        continue;
      }
      const target = new URL(name, `file://${path}`).pathname;
      const found = [target, `${target}.ts`, `${target}.tsx`].find((candidate) => FILES.has(candidate));
      // What is not a source file (a stylesheet, a text bundle) imports nothing further.
      if (found !== undefined) seen.add(found);
    }
  }
  return packages;
}

describe("what the fields of the filters bring with them", () => {
  test("neither the layout library nor the canvas", () => {
    const packages = packagesOf("/src/utils/filterFields.ts");
    expect(packages).not.toContain("@dagrejs/dagre");
    expect(packages).not.toContain("@xyflow/react");
  });

  test("nor does the page of the results to check, which shares what is decided with the picture", () => {
    const packages = packagesOf("/src/pages/ResultsToCheck.tsx");
    expect(packages).not.toContain("@dagrejs/dagre");
    expect(packages).not.toContain("@xyflow/react");
    expect(packages).toContain("@tanstack/react-query");
  });

  test("the scan does follow imports to the layout library", () => {
    expect(packagesOf("/src/utils/lineageColours.ts")).toContain("@dagrejs/dagre");
  });
});

describe("the switch for the paths with something to check", () => {
  const fields = { toCheckOnly: LINEAGE_FIELDS.toCheckOnly };
  const value = (search: string) => resolveValues(fields, readAddress(fields, search), { toCheckOnly: false }).toCheckOnly;

  test("is read from the address, and a word that is not a yes or a no is dropped", () => {
    expect(value("?toCheckOnly=true")).toBe(true);
    expect(value("")).toBe(false);
    expect(value("?toCheckOnly=yes")).toBe(false);
    expect(readAddress(fields, "?toCheckOnly=yes").invalid).toContain("toCheckOnly");
  });

  test("is not remembered, is no filter and is no part of a request", () => {
    expect(LINEAGE_FIELDS.toCheckOnly.stored).toBeNull();
    expect(LINEAGE_FIELDS.toCheckOnly.filter).toBe(false);
    expect(paramsOf(fields, { toCheckOnly: true })).toEqual({});
  });

  test("is said by a copied link only when it is on", () => {
    expect(buildSearch(new URLSearchParams(), fields, { toCheckOnly: false }, false, true)).toBe("");
    expect(buildSearch(new URLSearchParams(), fields, { toCheckOnly: true }, false, true)).toBe("?toCheckOnly=true");
  });
});
