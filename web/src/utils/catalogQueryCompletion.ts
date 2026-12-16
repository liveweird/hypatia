// The catalog query bar's completion source: a PURE function of the text before the cursor and
// the server's vocabulary. Best effort by design: it recognises the common contexts with small
// heuristics instead of parsing, and an ambiguous prefix answers `null` (no suggestions).

import type { Completion } from "@codemirror/autocomplete";
import type { QueryCompletionResult } from "../components/QueryEditor";
import type { QueryVocabulary } from "../api/queries";
import { CLAUSE_KEYWORDS, OPERATOR_KEYWORDS, quoteIfNeeded, stringLiteral } from "./catalogQueryLanguage";

type Property = QueryVocabulary["labels"][number]["properties"][number];

const NAME = "[A-Za-z_]\\w*|`(?:[^`]|``)*`";
const PARTIAL_NAME = /^[\w`]*$/;
const WORD = /^\w*$/;

function startsWith(value: string, partial: string): boolean {
  return value.toLowerCase().startsWith(partial.toLowerCase());
}

function unquote(raw: string): string {
  return raw.startsWith("`") && raw.endsWith("`") ? raw.slice(1, -1).replace(/``/g, "`") : raw;
}

function escapeRegExp(text: string): string {
  return text.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}

/** The innermost bracket still open at the end of `text`, ignoring brackets inside quoted runs. */
function openBracket(text: string): { type: "(" | "["; index: number } | null {
  const stack: { type: "(" | "["; index: number }[] = [];
  let quote: string | null = null;
  for (let i = 0; i < text.length; i += 1) {
    const ch = text[i];
    if (quote !== null) {
      if (ch === "\\" && quote !== "`") i += 1;
      else if (ch === quote) quote = null;
    } else if (ch === "'" || ch === '"' || ch === "`") quote = ch;
    else if (ch === "(" || ch === "[") stack.push({ type: ch, index: i });
    else if (ch === ")" || ch === "]") stack.pop();
  }
  return stack.at(-1) ?? null;
}

function labelOfVariable(text: string, variable: string): string | null {
  const match = new RegExp(`\\(\\s*${escapeRegExp(variable)}\\s*:\\s*(${NAME})`).exec(text);
  return match ? unquote(match[1]) : null;
}

/** The relationship type a variable was declared with (`[r:HAS]`), or null when it is not one or is untyped. */
function relationshipOfVariable(text: string, variable: string): { type: string | null } | null {
  const match = new RegExp(`\\[\\s*${escapeRegExp(variable)}\\s*(?::\\s*(${NAME}))?`).exec(text);
  return match ? { type: match[1] ? unquote(match[1]) : null } : null;
}

function nameOption(name: string, detail?: string): Completion {
  return { label: name, detail, apply: quoteIfNeeded(name) };
}

function unique<T>(values: T[]): T[] {
  return [...new Set(values)];
}

/** `<variable>.<partial>` at the very end of `text`. */
function trailingDotAccess(text: string): { variable: string; partial: string } | null {
  const dot = text.lastIndexOf(".");
  if (dot === -1) return null;
  const partial = text.slice(dot + 1);
  if (!WORD.test(partial)) return null;
  let start = dot;
  while (start > 0 && /\w/.test(text[start - 1])) start -= 1;
  const variable = text.slice(start, dot);
  return /^[A-Za-z_]\w*$/.test(variable) ? { variable, partial } : null;
}

function propertiesOf(text: string, variable: string, vocabulary: QueryVocabulary): Property[] {
  const relationship = relationshipOfVariable(text, variable);
  if (relationship) {
    const known = vocabulary.relationships.filter((r) => relationship.type === null || r.name === relationship.type);
    return known.flatMap((r) => r.properties);
  }
  const label = labelOfVariable(text, variable);
  const labels = label ? vocabulary.labels.filter((l) => l.name === label) : vocabulary.labels;
  return labels.flatMap((l) => l.properties);
}

function propertyCompletions(text: string, vocabulary: QueryVocabulary): QueryCompletionResult {
  const access = trailingDotAccess(text);
  if (!access) return null;
  const names = unique(propertiesOf(text, access.variable, vocabulary).map((p) => p.name));
  const options = names.filter((n) => startsWith(n, access.partial)).map((n) => nameOption(n));
  return { from: text.length - access.partial.length, options };
}

/** After `v.prop =` or `v.prop <>` with nothing typed yet: the values the property can take. */
function valueCompletions(text: string, vocabulary: QueryVocabulary): QueryCompletionResult {
  const match = /(?:=|<>)\s*$/.exec(text);
  if (!match) return null;
  const access = trailingDotAccess(text.slice(0, match.index).trimEnd());
  if (!access) return null;
  const values = propertiesOf(text, access.variable, vocabulary).find((p) => p.name === access.partial)?.values;
  if (!values || values.length === 0) return null;
  return { from: text.length, options: values.map((value) => ({ label: stringLiteral(value) })) };
}

function bracketCompletions(text: string, vocabulary: QueryVocabulary): QueryCompletionResult {
  const bracket = openBracket(text);
  if (!bracket) return null;
  const inner = text.slice(bracket.index + 1);
  const separator = Math.max(inner.lastIndexOf(":"), inner.lastIndexOf("|"));
  if (separator === -1 || inner.includes("{")) return null;
  const partial = inner.slice(separator + 1);
  if (!PARTIAL_NAME.test(partial)) return null;
  const from = text.length - partial.length;
  if (bracket.type === "(") {
    const options = vocabulary.labels.filter((l) => startsWith(l.name, partial)).map((l) => nameOption(l.name));
    return { from, options };
  }
  // The vocabulary does not say which relationship fits which label, so every type is offered.
  const options = vocabulary.relationships
    .filter((r) => startsWith(r.name, partial))
    .map((r) => nameOption(r.name, r.description));
  return { from, options };
}

function keywordCompletions(text: string): QueryCompletionResult {
  let wordStart = text.length;
  while (wordStart > 0 && /[A-Za-z]/.test(text[wordStart - 1])) wordStart -= 1;
  const word = text.slice(wordStart);
  const before = text.slice(0, wordStart).trimEnd();
  const bracket = openBracket(text);
  // A name being typed inside a pattern is not a keyword position.
  if (bracket && (bracket.type === "[" || !/\s/.test(text.slice(bracket.index + 1).trim()))) return null;
  const clauseStart = before === "" || before.endsWith(")");
  if (word === "" && !clauseStart) return null;
  const words: readonly string[] = word === "" ? CLAUSE_KEYWORDS : [...CLAUSE_KEYWORDS, ...OPERATOR_KEYWORDS];
  const options = words.filter((w) => w.startsWith(word.toUpperCase())).map((w) => ({ label: w }));
  return options.length === 0 ? null : { from: wordStart, options };
}

/** Inside `RETURN a, b`: the variables the patterns before it bind. */
function returnCompletions(text: string): QueryCompletionResult {
  const clause = /\bRETURN\s+(?:DISTINCT\s+)?(?:\w+\s*,\s*)*(\w*)$/i.exec(text);
  if (!clause) return null;
  const partial = clause[1];
  const bound = [...text.slice(0, clause.index).matchAll(/[([]\s*([A-Za-z_]\w*)\s*[:)\]{]/g)].map((match) => match[1]);
  const options = unique(bound).filter((name) => name !== partial && name.startsWith(partial));
  return { from: text.length - partial.length, options: options.map((name) => ({ label: name })) };
}

/** The completion source for `QueryEditor`: `textBeforeCursor` is everything up to the cursor. */
export function queryCompletions(textBeforeCursor: string, vocabulary: QueryVocabulary): QueryCompletionResult {
  return (
    valueCompletions(textBeforeCursor, vocabulary) ??
    propertyCompletions(textBeforeCursor, vocabulary) ??
    bracketCompletions(textBeforeCursor, vocabulary) ??
    returnCompletions(textBeforeCursor) ??
    keywordCompletions(textBeforeCursor)
  );
}
