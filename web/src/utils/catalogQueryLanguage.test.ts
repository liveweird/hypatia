import { describe, expect, test } from "vitest";
import { StringStream } from "@codemirror/language";
import { catalogQueryStream, quoteIfNeeded, stringLiteral } from "./catalogQueryLanguage";

/** The token classes of one line, whitespace skipped. */
function tokens(line: string): Array<[string, string]> {
  const stream = new StringStream(line, 2, 2);
  const out: Array<[string, string]> = [];
  while (!stream.eol()) {
    const kind = catalogQueryStream.token(stream, null);
    if (kind !== null) out.push([stream.current(), kind]);
    stream.start = stream.pos;
  }
  return out;
}

describe("catalogQueryStream", () => {
  test("colours keywords, names, strings, numbers and the regex operator", () => {
    expect(tokens("MATCH (t:Table) WHERE t.name =~ '.*_id' AND t.n < 16")).toEqual([
      ["MATCH", "keyword"],
      ["(", "punctuation"],
      ["t", "variableName"],
      [":", "punctuation"],
      ["Table", "variableName"],
      [")", "punctuation"],
      ["WHERE", "keyword"],
      ["t", "variableName"],
      [".", "punctuation"],
      ["name", "variableName"],
      ["=~", "operator"],
      ["'.*_id'", "string"],
      ["AND", "keyword"],
      ["t", "variableName"],
      [".", "punctuation"],
      ["n", "variableName"],
      ["<", "operator"],
      ["16", "number"],
    ]);
  });

  test("keywords are case-insensitive and literals are atoms", () => {
    expect(tokens("where x is not null")).toEqual([
      ["where", "keyword"],
      ["x", "variableName"],
      ["is", "keyword"],
      ["not", "keyword"],
      ["null", "atom"],
    ]);
  });

  test("arrows and variable-length hops", () => {
    expect(tokens("-[:REFERENCES*1..3]->").map(([text]) => text)).toEqual([
      "-", "[", ":", "REFERENCES", "*", "1", "..", "3", "]", "->",
    ]);
  });

  test("an unterminated string is invalid and does not loop", () => {
    expect(tokens("WHERE a = 'oops")).toContainEqual(["'oops", "invalid"]);
  });
});

describe("quoting", () => {
  test("a plain identifier stays bare, anything else is backticked", () => {
    expect(quoteIfNeeded("Table")).toBe("Table");
    expect(quoteIfNeeded("data type")).toBe("`data type`");
    expect(quoteIfNeeded("MATCH")).toBe("`MATCH`");
    expect(quoteIfNeeded("we`ird")).toBe("`we``ird`");
  });

  test("string literals escape quotes and backslashes", () => {
    expect(stringLiteral("it's")).toBe("'it\\'s'");
    expect(stringLiteral("a\\b")).toBe("'a\\\\b'");
  });
});
