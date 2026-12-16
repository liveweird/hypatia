// The catalog query language's lexical side: a CodeMirror `StreamParser` (presentational
// highlighting only) and the quoting helpers completion uses. The server is the one
// authoritative lexer and validator (`POST /query/check`); nothing here rejects a query.

import { HighlightStyle, type StreamParser, type StringStream } from "@codemirror/language";
import { tags, type Tag } from "@lezer/highlight";

/** Clause keywords, also what completion offers where a clause may start. */
export const CLAUSE_KEYWORDS = ["MATCH", "WHERE", "RETURN", "LIMIT"] as const;

/** Words of an expression: boolean and comparison operators and the existence test. */
export const OPERATOR_KEYWORDS = [
  "AND",
  "OR",
  "NOT",
  "IN",
  "IS",
  "CONTAINS",
  "STARTS",
  "ENDS",
  "WITH",
  "EXISTS",
] as const;

const LITERAL_KEYWORDS = ["NULL", "TRUE", "FALSE"] as const;

const KEYWORDS = new Set<string>([...CLAUSE_KEYWORDS, ...OPERATOR_KEYWORDS]);
const LITERALS = new Set<string>(LITERAL_KEYWORDS);
const RESERVED = new Set<string>([...KEYWORDS, ...LITERALS]);

/** A name as a query writes it: plain when it is an identifier, backticked (doubling any backtick) otherwise. */
export function quoteIfNeeded(name: string): string {
  return /^[A-Za-z_]\w*$/.test(name) && !RESERVED.has(name.toUpperCase()) ? name : `\`${name.replace(/`/g, "``")}\``;
}

/** A value as a single-quoted string literal. */
export function stringLiteral(value: string): string {
  return `'${value.replace(/\\/g, "\\\\").replace(/'/g, "\\'")}'`;
}

// Mapped explicitly so the highlighting does not depend on CodeMirror's legacy name table.
const TOKEN_TABLE: Record<string, Tag> = {
  keyword: tags.keyword,
  atom: tags.atom,
  variableName: tags.variableName,
  string: tags.string,
  number: tags.number,
  comment: tags.comment,
  operator: tags.operator,
  punctuation: tags.punctuation,
  invalid: tags.invalid,
};

const SINGLE_QUOTED = /^'(?:[^'\\]|\\.)*'/;
const DOUBLE_QUOTED = /^"(?:[^"\\]|\\.)*"/;
const BACKTICKED = /^`(?:[^`]|``)*`/;
const NUMBER = /^\d+(?:\.\d+)?/;
const IDENTIFIER = /^[A-Za-z_]\w*/;
const TWO_CHARACTER_OPERATORS = ["=~", "<=", ">=", "<>", "->", "<-", ".."];
const ONE_CHARACTER_OPERATORS = new Set(["=", "<", ">", "-"]);
const PUNCTUATION = new Set(["(", ")", "[", "]", "{", "}", ",", ":", ".", "|", "*"]);

function token(stream: StringStream): string | null {
  if (stream.eatSpace()) return null;
  if (stream.match("//")) {
    stream.skipToEnd();
    return "comment";
  }
  if (stream.match(SINGLE_QUOTED) || stream.match(DOUBLE_QUOTED)) return "string";
  if (stream.match(/^['"]/)) {
    // An unterminated string colours the rest of the line instead of looping.
    stream.skipToEnd();
    return "invalid";
  }
  if (stream.match(BACKTICKED)) return "variableName";
  if (stream.match(NUMBER)) return "number";
  for (const operator of TWO_CHARACTER_OPERATORS) {
    if (stream.match(operator)) return "operator";
  }
  if (stream.match(IDENTIFIER)) {
    const word = stream.current().toUpperCase();
    if (LITERALS.has(word)) return "atom";
    return KEYWORDS.has(word) ? "keyword" : "variableName";
  }
  const character = stream.next();
  if (character == null) return null;
  if (ONE_CHARACTER_OPERATORS.has(character)) return "operator";
  return PUNCTUATION.has(character) ? "punctuation" : "invalid";
}

export const catalogQueryStream: StreamParser<null> = {
  name: "catalogQuery",
  startState: () => null,
  token,
  tokenTable: TOKEN_TABLE,
};

/** One style for both themes: CodeMirror's default one is made for a light page and cannot be read on a dark one. */
const colour = (name: string, light: number, dark: number) =>
  `light-dark(var(--mantine-color-${name}-${light}), var(--mantine-color-${name}-${dark}))`;

export const queryHighlightStyle = HighlightStyle.define([
  { tag: tags.keyword, color: colour("hypatia", 7, 3), fontWeight: "600" },
  { tag: tags.string, color: colour("teal", 9, 4) },
  { tag: [tags.number, tags.atom], color: colour("blue", 8, 4) },
  { tag: tags.comment, color: "var(--mantine-color-dimmed)", fontStyle: "italic" },
  { tag: tags.invalid, color: colour("red", 8, 5) },
]);
