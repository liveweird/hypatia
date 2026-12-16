// The form behind "Build a query", without its looks: a model of a simple question and the text it becomes. The result is
// an ordinary query, so whoever used the form can go on from there by hand. Ported from Toadie and fitted to the catalog.

import type { AssetKind } from "../api/assets";
import { MAX_QUERY_LENGTH, type QueryVocabulary } from "../api/queries";
import { quoteIfNeeded, stringLiteral } from "./catalogQueryLanguage";

export const MAX_GUIDED_CONDITIONS = 8;

export type GuidedProperty = QueryVocabulary["labels"][number]["properties"][number];

export type GuidedOperator =
  | "eq"
  | "neq"
  | "lt"
  | "lte"
  | "gt"
  | "gte"
  | "has"
  | "hasNot"
  | "contains"
  | "startsWith"
  | "endsWith"
  | "isNull"
  | "isNotNull";

export type GuidedCondition = { property: string; operator: GuidedOperator; value: string };

/** A relationship read in one direction: the way a person says it, not the way an arrow is drawn. */
export type GuidedRelation = "contains" | "within" | "references" | "referencedBy" | "derivedFrom" | "feeds" | "duplicates";

export type GuidedConnection = {
  relation: GuidedRelation;
  target: AssetKind;
  conditions: GuidedCondition[];
  /** Also through others: a copy of a copy, not only the direct one. */
  chain: boolean;
  /** Asks for those WITHOUT such a connection. */
  absent: boolean;
};

export type GuidedQuery = {
  kind: AssetKind | null;
  conditions: GuidedCondition[];
  connection: GuidedConnection | null;
  returns: "start" | "target" | "both";
};

export type GuidedIssueCode = "kindRequired" | "propertyRequired" | "valueRequired" | "numberInvalid" | "queryTooLong";
type GuidedIssue = { path: string; code: GuidedIssueCode };
export type GuidedResult = { query: string; issues: GuidedIssue[] };

const EMPTY_TESTS: GuidedOperator[] = ["isNull", "isNotNull"];
const OPERATORS: Record<GuidedProperty["type"], GuidedOperator[]> = {
  STRING: ["contains", "eq", "neq", "startsWith", "endsWith", ...EMPTY_TESTS],
  NUMBER: ["eq", "neq", "lt", "lte", "gt", "gte", ...EMPTY_TESTS],
  BOOLEAN: ["eq"],
  LIST: ["has", "hasNot", ...EMPTY_TESTS],
};

const COMPARISONS: Partial<Record<GuidedOperator, string>> = {
  eq: "=",
  lt: "<",
  lte: "<=",
  gt: ">",
  gte: ">=",
};

const LEVELS: AssetKind[] = ["DATABASE", "SCHEMA", "TABLE", "COLUMN"];
const LINKED: AssetKind[] = ["TABLE", "COLUMN"];
const NUMBER = /^-?\d+(?:\.\d+)?$/;
// "1,5" is one and a half; "1,000" may be a thousand or one, so it is asked for again.
const DECIMAL_COMMA = /^(-?\d+),(\d{1,2})$/;

export const EMPTY_GUIDED_QUERY: GuidedQuery = { kind: null, conditions: [], connection: null, returns: "start" };

export function operatorsOf(property: GuidedProperty): GuidedOperator[] {
  // A closed list of values is picked from, so looking for a part of one makes no sense.
  if (property.type === "STRING" && property.values) return ["eq", "neq", ...EMPTY_TESTS];
  // A newer server may have a type this build has not heard of.
  return OPERATORS[property.type] ?? ["eq", ...EMPTY_TESTS];
}

export function needsValue(operator: GuidedOperator): boolean {
  return !EMPTY_TESTS.includes(operator);
}

/** What an asset of `kind` can be connected by. Only tables and columns are linked; everything else only holds or is held. */
export function relationsOf(kind: AssetKind): GuidedRelation[] {
  const held: GuidedRelation[] = [
    ...(kind === "COLUMN" ? [] : (["contains"] as const)),
    ...(kind === "DATABASE" ? [] : (["within"] as const)),
  ];
  return LINKED.includes(kind) ? [...held, "references", "referencedBy", "derivedFrom", "feeds", "duplicates"] : held;
}

/** What can be at the other end, the nearest first. */
export function targetsOf(kind: AssetKind, relation: GuidedRelation): AssetKind[] {
  const level = LEVELS.indexOf(kind);
  if (relation === "contains") return LEVELS.slice(level + 1);
  if (relation === "within") return LEVELS.slice(0, level).reverse();
  return kind === "TABLE" ? LINKED : [...LINKED].reverse();
}

function isLink(relation: GuidedRelation): boolean {
  return relation !== "contains" && relation !== "within";
}

/** A chain of links runs from table to table or from column to column, never between the two. */
export function canChain(kind: AssetKind, { relation, target }: GuidedConnection): boolean {
  return isLink(relation) && kind === target;
}

export function connectionOf(kind: AssetKind, relation: GuidedRelation): GuidedConnection {
  return { relation, target: targetsOf(kind, relation)[0], conditions: [], chain: false, absent: false };
}

export function propertiesOf(vocabulary: QueryVocabulary, kind: AssetKind): GuidedProperty[] {
  // Its own number is nothing a person asks for.
  return vocabulary.labels.find((label) => label.kind === kind)?.properties.filter((property) => property.name !== "id") ?? [];
}

function labelOf(vocabulary: QueryVocabulary, kind: AssetKind): string {
  return vocabulary.labels.find((label) => label.kind === kind)?.name ?? kind;
}

/** `text` as a regular expression that matches exactly it. */
function escapeRegex(text: string): string {
  return text.replace(/[\\^$.*+?()[\]{}|]/g, "\\$&");
}

function numberOf(value: string): string | null {
  const number = value.trim().replace(DECIMAL_COMMA, "$1.$2");
  return NUMBER.test(number) ? number : null;
}

/** Free text is compared without regard to case: nobody remembers how a name they look for was written. */
function textPattern(operator: GuidedOperator, value: string): string {
  const text = escapeRegex(value);
  const before = operator === "contains" || operator === "endsWith" ? ".*" : "";
  const after = operator === "contains" || operator === "startsWith" ? ".*" : "";
  return stringLiteral(`(?i)${before}${text}${after}`);
}

function comparison(left: string, { operator, value }: GuidedCondition, property: GuidedProperty): string | GuidedIssueCode {
  if (operator === "isNull") return `${left} IS NULL`;
  if (operator === "isNotNull") return `${left} IS NOT NULL`;
  if (value.trim() === "") return "valueRequired";
  if (property.type === "BOOLEAN") return value === "true" ? left : `NOT ${left}`;
  if (property.type === "LIST") return `${operator === "hasNot" ? "NOT " : ""}${stringLiteral(value)} IN ${left}`;
  const number = property.type === "NUMBER" ? numberOf(value) : null;
  if (property.type === "NUMBER" && number === null) return "numberInvalid";
  const exact = number !== null || property.values !== null;
  const literal = number ?? stringLiteral(value);
  // Somebody who asks for what is not x means what has nothing there as well; the language alone would leave it out.
  if (operator === "neq") return `(${exact ? `${left} <> ${literal}` : `NOT ${left} =~ ${textPattern("eq", value)}`} OR ${left} IS NULL)`;
  return exact ? `${left} ${COMPARISONS[operator]} ${literal}` : `${left} =~ ${textPattern(operator, value)}`;
}

function conditionsText(
  variable: string,
  conditions: GuidedCondition[],
  properties: GuidedProperty[],
  path: string,
  issues: GuidedIssue[],
): string[] {
  return conditions.flatMap((condition, index) => {
    const property = properties.find((candidate) => candidate.name === condition.property);
    if (!property) {
      issues.push({ path: `${path}.${index}.property`, code: "propertyRequired" });
      return [];
    }
    const text = comparison(`${variable}.${quoteIfNeeded(property.name)}`, condition, property);
    if (text === "valueRequired" || text === "numberInvalid") {
      issues.push({ path: `${path}.${index}.value`, code: text });
      return [];
    }
    return [text];
  });
}

function arrow(kind: AssetKind, connection: GuidedConnection): string {
  const { relation, target, chain } = connection;
  const steps = Math.abs(LEVELS.indexOf(kind) - LEVELS.indexOf(target));
  switch (relation) {
    case "contains":
      return `-[:HAS${steps > 1 ? `*${steps}` : ""}]->`;
    case "within":
      return `<-[:HAS${steps > 1 ? `*${steps}` : ""}]-`;
    case "references":
      return `-[:REFERENCES${chain ? "*" : ""}]->`;
    case "referencedBy":
      return `<-[:REFERENCES${chain ? "*" : ""}]-`;
    case "derivedFrom":
      return `-[:DERIVED_FROM${chain ? "*" : ""}]->`;
    case "feeds":
      return `<-[:DERIVED_FROM${chain ? "*" : ""}]-`;
    case "duplicates":
      return `-[:DUPLICATES${chain ? "*" : ""}]-`;
  }
}

/** The conditions that still make sense about an asset of `kind`. */
function keptFor(vocabulary: QueryVocabulary, kind: AssetKind, conditions: GuidedCondition[]): GuidedCondition[] {
  const names = new Set(propertiesOf(vocabulary, kind).map((property) => property.name));
  return conditions.filter((condition) => names.has(condition.property));
}

/** `guided` looking for something else. */
export function withKind(guided: GuidedQuery, kind: AssetKind, vocabulary: QueryVocabulary): GuidedQuery {
  return { ...EMPTY_GUIDED_QUERY, kind, conditions: keptFor(vocabulary, kind, guided.conditions) };
}

export function withRelation(connection: GuidedConnection, kind: AssetKind, relation: GuidedRelation, vocabulary: QueryVocabulary): GuidedConnection {
  const targets = targetsOf(kind, relation);
  // From one kind of link to another the other end stays; what contains an asset says nothing about what it is linked to.
  const target = isLink(relation) && isLink(connection.relation) ? connection.target : targets[0];
  return withTarget({ ...connection, relation }, kind, target, vocabulary);
}

export function withTarget(connection: GuidedConnection, kind: AssetKind, target: AssetKind, vocabulary: QueryVocabulary): GuidedConnection {
  const next = { ...connection, target, conditions: keptFor(vocabulary, target, connection.conditions) };
  return { ...next, chain: next.chain && canChain(kind, next) };
}

/** The query `guided` stands for, or what is still missing from it. */
export function buildGuidedQuery(guided: GuidedQuery, vocabulary: QueryVocabulary): GuidedResult {
  const { kind, connection } = guided;
  if (kind === null) return { query: "", issues: [{ path: "kind", code: "kindRequired" }] };
  const issues: GuidedIssue[] = [];
  const start = `(a:${labelOf(vocabulary, kind)})`;
  const own = conditionsText("a", guided.conditions, propertiesOf(vocabulary, kind), "conditions", issues);
  let match = start;
  let where = own;
  if (connection) {
    const other = `(b:${labelOf(vocabulary, connection.target)})`;
    const theirs = conditionsText("b", connection.conditions, propertiesOf(vocabulary, connection.target), "connection.conditions", issues);
    if (connection.absent) {
      const condition = theirs.length > 0 ? ` WHERE ${theirs.join(" AND ")}` : "";
      where = [...own, `NOT EXISTS { (a)${arrow(kind, connection)}${other}${condition} }`];
    } else {
      match = `${start}${arrow(kind, connection)}${other}`;
      where = [...own, ...theirs];
    }
  }
  if (issues.length > 0) return { query: "", issues };
  const returns = !connection || connection.absent || guided.returns === "start" ? "a" : guided.returns === "target" ? "b" : "a, b";
  const query = [`MATCH ${match}`, ...(where.length > 0 ? [`WHERE ${where.join("\n  AND ")}`] : []), `RETURN ${returns}`].join("\n");
  return query.length > MAX_QUERY_LENGTH ? { query: "", issues: [{ path: "query", code: "queryTooLong" }] } : { query, issues: [] };
}
