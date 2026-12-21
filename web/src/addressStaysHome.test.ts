import { describe, expect, test } from "vitest";
import indexHtml from "../index.html?raw";

// The address of a view carries filters (ids and keys of the catalog's own things). It must not leave for another site: the server
// sends `Referrer-Policy: no-referrer` (pinned by its ServerTest), and nothing in the SPA may widen that or open another site in a
// way that carries the page.

// Build-time expanded, like the locale parity test: no fs and no node types.
const MODULES = import.meta.glob<string>(["./**/*.{ts,tsx}", "!./**/*.test.{ts,tsx}", "!./api/schema.ts", "!./test/**"], {
  eager: true,
  query: "?raw",
  import: "default",
});

describe("the address of a view does not leave for another site", () => {
  const files = Object.entries(MODULES).map(([path, text]) => ({ path, text }));

  test("the page sets no referrer policy of its own, so the server's no-referrer holds", () => {
    expect(files.length).toBeGreaterThan(100);
    expect(indexHtml).not.toMatch(/referrer/i);
    expect(files.filter(({ text }) => /referrerPolicy|document\.referrer|referrerpolicy/i.test(text)).map(({ path }) => path)).toEqual([]);
  });

  test("a link that opens another window says noopener and noreferrer", () => {
    const opening = files.filter(({ text }) => text.includes("_blank"));
    expect(opening.length).toBeGreaterThan(0);
    for (const { path, text } of opening) {
      expect(text.match(/_blank/g)?.length, path).toBe(text.match(/rel="noopener noreferrer"/g)?.length);
    }
  });

  test("nothing opens a window by script, where the address would go along", () => {
    expect(files.filter(({ text }) => /window\.open\(/.test(text)).map(({ path }) => path)).toEqual([]);
  });
});
