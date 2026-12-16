import { describe, expect, test } from "vitest";
import packageJson from "../../package.json?raw";

// Source scan (the locales/unusedKeys.test.ts idiom: `import.meta.glob` with `?raw`): Markdown
// rendering has ONE hardened home, so the parser is imported from exactly one place and raw
// HTML is never switched on anywhere.
const SOURCES = import.meta.glob("../**/*.{ts,tsx}", { eager: true, query: "?raw", import: "default" }) as Record<string, string>;
const PRODUCTION = Object.entries(SOURCES).filter(([path]) => !/\.test\.tsx?$/.test(path) && !path.includes("/test/"));

const importersOf = (pkg: string) => PRODUCTION.filter(([, text]) => new RegExp(`from\\s+["']${pkg}["']`).test(text)).map(([path]) => path.replace("../", ""));

describe("Markdown rendering stays in its one home", () => {
  test("react-markdown is imported only by MarkdownView", () => {
    expect(importersOf("react-markdown")).toEqual(["components/MarkdownView.tsx"]);
  });

  test("rehype-raw is nowhere: not imported, not a dependency", () => {
    expect(importersOf("rehype-raw")).toEqual([]);
    expect(PRODUCTION.some(([, text]) => /rehypeRaw/.test(text))).toBe(false);
    expect(packageJson).not.toContain("rehype-raw");
  });

  test("no source switches raw HTML on", () => {
    for (const [path, text] of PRODUCTION) {
      expect(text, path).not.toMatch(/allowDangerousHtml\s*[:=]/);
      expect(text, path).not.toMatch(/dangerouslySetInnerHTML\s*=/);
    }
  });
});
