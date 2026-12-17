import { describe, expect, test } from "vitest";
import { clampText, hiddenCharacters, isCut, visibleParts, withoutHidden } from "./visibleText";

describe("visibleParts", () => {
  test("plain text is one run, line breaks and tabs included", () => {
    expect(visibleParts("two\nlines\tand a tab")).toEqual([{ kind: "text", text: "two\nlines\tand a tab" }]);
    expect(visibleParts("")).toEqual([]);
  });

  test("the zero-width joiners are marked and dropped from the text", () => {
    expect(visibleParts("a\u200Cb\u200Dc")).toEqual([
      { kind: "text", text: "a" },
      { kind: "mark", code: "U+200C", category: "format" },
      { kind: "text", text: "b" },
      { kind: "mark", code: "U+200D", category: "format" },
      { kind: "text", text: "c" },
    ]);
  });

  test("a bidi override, a byte order mark, a soft hyphen and a tag character are format marks", () => {
    const codes = visibleParts("\u202Ex\uFEFFy\u00ADz\u{E0041}").flatMap((part) => (part.kind === "mark" ? [part.code] : []));
    expect(codes).toEqual(["U+202E", "U+FEFF", "U+00AD", "U+E0041"]);
  });

  test("control characters are marked, but a carriage return before a line break is a Windows line end", () => {
    expect(visibleParts("a\u0000b")).toEqual([
      { kind: "text", text: "a" },
      { kind: "mark", code: "U+0000", category: "control" },
      { kind: "text", text: "b" },
    ]);
    expect(visibleParts("a\r\nb")).toEqual([{ kind: "text", text: "a\r\nb" }]);
    expect(visibleParts("a\rb").filter((part) => part.kind === "mark")).toEqual([
      { kind: "mark", code: "U+000D", category: "control" },
    ]);
  });

  test("line and paragraph separators and the blank fillers are marked", () => {
    const marks = visibleParts("a\u2028b\u2029c\u3164d\u034Fe\u2800f").flatMap((part) => (part.kind === "mark" ? [part] : []));
    expect(marks.map((mark) => [mark.code, mark.category])).toEqual([
      ["U+2028", "separator"],
      ["U+2029", "separator"],
      ["U+3164", "filler"],
      ["U+034F", "filler"],
      ["U+2800", "filler"],
    ]);
  });

  test("letters, emoji and ordinary spaces are never marked", () => {
    const text = "Zażółć gęślą jaźń 👩\u200D🔬 — naïve\u00A0text";
    // The emoji sequence holds a zero-width joiner on purpose: it is a mark too, because it cannot be seen.
    expect(visibleParts(text).filter((part) => part.kind === "mark")).toEqual([
      { kind: "mark", code: "U+200D", category: "format" },
    ]);
    expect(visibleParts("Zażółć gęślą jaźń — naïve\u00A0text")).toEqual([
      { kind: "text", text: "Zażółć gęślą jaźń — naïve\u00A0text" },
    ]);
  });
});

describe("clampText", () => {
  test("a short text is left whole", () => {
    expect(clampText("short", 10, 3)).toEqual({ shown: "short", hidden: 0 });
  });

  test("a long text is cut at the limit and says how many characters are left out", () => {
    expect(clampText("abcdefghij", 4, 3)).toEqual({ shown: "abcd", hidden: 6 });
  });

  test("a text with too many lines is cut before the first line over the limit", () => {
    expect(clampText("one\ntwo\nthree\nfour", 100, 2)).toEqual({ shown: "one\ntwo", hidden: 11 });
    expect(clampText("one\ntwo", 100, 2)).toEqual({ shown: "one\ntwo", hidden: 0 });
  });

  test("it counts and cuts whole characters, never half of an emoji", () => {
    expect(clampText("a😀b😀c", 2, 3)).toEqual({ shown: "a😀", hidden: 3 });
  });
});

describe("withoutHidden and hiddenCharacters", () => {
  test("what draws nothing is taken out, and line breaks and tabs stay", () => {
    expect(withoutHidden("a\u200Cb\u200Dc\nd\te")).toBe("abc\nd\te");
    expect(withoutHidden("plain")).toBe("plain");
    expect(withoutHidden("")).toBe("");
  });

  test("each hiding character is listed once with how often it comes, in the order it first appears", () => {
    expect(hiddenCharacters("a\u200Cb\u202Ec\u200Cd")).toEqual([
      { code: "U+200C", count: 2 },
      { code: "U+202E", count: 1 },
    ]);
    expect(hiddenCharacters("nothing here")).toEqual([]);
  });
});

describe("isCut", () => {
  test("a text is cut when a list would not show all of it: too long, or too many lines", () => {
    expect(isCut("short")).toBe(false);
    expect(isCut("x".repeat(280))).toBe(false);
    expect(isCut("x".repeat(281))).toBe(true);
    expect(isCut("1\n2\n3\n4\n5")).toBe(false);
    expect(isCut("1\n2\n3\n4\n5\n6")).toBe(true);
  });
});
