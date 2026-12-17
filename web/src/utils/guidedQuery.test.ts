import { describe, expect, it } from "vitest";
import type { AssetKind } from "../api/assets";
import type { QueryVocabulary } from "../api/queries";
import {
  EMPTY_GUIDED_QUERY,
  buildGuidedQuery,
  canChain,
  connectionOf,
  operatorsOf,
  propertiesOf,
  relationsOf,
  targetsOf,
  withKind,
  withRelation,
  withTarget,
  type GuidedCondition,
  type GuidedOperator,
  type GuidedProperty,
  type GuidedQuery,
} from "./guidedQuery";

const property = (name: string, type: GuidedProperty["type"], values: string[] | null = null): GuidedProperty => ({
  name,
  type,
  description: "",
  values,
});
const PROPERTIES = [
  property("id", "NUMBER"),
  property("name", "STRING"),
  property("origin", "STRING", ["MANUAL_INPUT"]),
  property("byteLength", "NUMBER"),
  property("primaryKey", "BOOLEAN"),
  property("classifications", "LIST", ["gdpr"]),
  property("owner", "STRING", ["payments"]),
];
const KINDS: AssetKind[] = ["DATABASE", "SCHEMA", "TABLE", "COLUMN"];
const vocabulary: QueryVocabulary = {
  labels: KINDS.map((kind) => ({ kind, name: kind[0] + kind.slice(1).toLowerCase(), properties: PROPERTIES })),
  relationships: [],
  examples: [],
};
const where = (property: string, operator: GuidedOperator, value = ""): GuidedCondition => ({ property, operator, value });
const build = (guided: Partial<GuidedQuery>) => buildGuidedQuery({ ...EMPTY_GUIDED_QUERY, kind: "COLUMN", ...guided }, vocabulary);

describe("buildGuidedQuery", () => {
  it.each([
    [where("name", "eq", "it's"), "a.name =~ '(?i)it\\'s'"],
    [where("name", "neq", "x"), "(NOT a.name =~ '(?i)x' OR a.name IS NULL)"],
    [where("name", "contains", "a.b"), "a.name =~ '(?i).*a\\\\.b.*'"],
    [where("name", "startsWith", "x"), "a.name =~ '(?i)x.*'"],
    [where("name", "endsWith", "x"), "a.name =~ '(?i).*x'"],
    [where("origin", "eq", "MANUAL_INPUT"), "a.origin = 'MANUAL_INPUT'"],
    [where("origin", "neq", "MANUAL_INPUT"), "(a.origin <> 'MANUAL_INPUT' OR a.origin IS NULL)"],
    [where("owner", "eq", "payments"), "a.owner = 'payments'"],
    [where("owner", "neq", "payments"), "(a.owner <> 'payments' OR a.owner IS NULL)"],
    [where("owner", "isNull"), "a.owner IS NULL"],
    [where("name", "isNull"), "a.name IS NULL"],
    [where("name", "isNotNull", "ignored"), "a.name IS NOT NULL"],
    [where("byteLength", "lt", " 8 "), "a.byteLength < 8"],
    [where("byteLength", "neq", "8"), "(a.byteLength <> 8 OR a.byteLength IS NULL)"],
    [where("byteLength", "gte", "1,5"), "a.byteLength >= 1.5"],
    [where("byteLength", "gt", "-5"), "a.byteLength > -5"],
    [where("primaryKey", "eq", "true"), "a.primaryKey"],
    [where("primaryKey", "eq", "false"), "NOT a.primaryKey"],
    [where("classifications", "has", "gdpr"), "'gdpr' IN a.classifications"],
    [where("classifications", "hasNot", "gdpr"), "NOT 'gdpr' IN a.classifications"],
  ])("writes the condition %o", (condition, text) => {
    expect(build({ conditions: [condition] })).toEqual({ query: `MATCH (a:Column)\nWHERE ${text}\nRETURN a`, issues: [] });
  });

  it("joins conditions and needs none", () => {
    expect(build({}).query).toBe("MATCH (a:Column)\nRETURN a");
    expect(build({ conditions: [where("name", "eq", "x"), where("byteLength", "isNull")] }).query).toBe(
      "MATCH (a:Column)\nWHERE a.name =~ '(?i)x'\n  AND a.byteLength IS NULL\nRETURN a",
    );
  });

  it("follows a connection in the direction a person says it", () => {
    const pattern = (kind: AssetKind, relation: Parameters<typeof connectionOf>[1], patch = {}) =>
      build({ kind, connection: { ...connectionOf(kind, relation), ...patch } }).query.split("\n")[0];
    expect(pattern("TABLE", "contains")).toBe("MATCH (a:Table)-[:HAS]->(b:Column)");
    expect(pattern("DATABASE", "contains", { target: "COLUMN" })).toBe("MATCH (a:Database)-[:HAS*3]->(b:Column)");
    expect(pattern("COLUMN", "within")).toBe("MATCH (a:Column)<-[:HAS]-(b:Table)");
    expect(pattern("COLUMN", "within", { target: "SCHEMA" })).toBe("MATCH (a:Column)<-[:HAS*2]-(b:Schema)");
    expect(pattern("TABLE", "references")).toBe("MATCH (a:Table)-[:REFERENCES]->(b:Table)");
    expect(pattern("TABLE", "referencedBy")).toBe("MATCH (a:Table)<-[:REFERENCES]-(b:Table)");
    expect(pattern("COLUMN", "derivedFrom", { chain: true })).toBe("MATCH (a:Column)-[:DERIVED_FROM*]->(b:Column)");
    expect(pattern("COLUMN", "feeds")).toBe("MATCH (a:Column)<-[:DERIVED_FROM]-(b:Column)");
    expect(pattern("COLUMN", "duplicates", { target: "TABLE" })).toBe("MATCH (a:Column)-[:DUPLICATES]-(b:Table)");
  });

  it("returns either end or both, and asks for what has no connection", () => {
    const connection = { ...connectionOf("TABLE", "contains"), conditions: [where("primaryKey", "eq", "true")] };
    const query = (patch: Partial<GuidedQuery>) => build({ kind: "TABLE", connection, ...patch }).query;
    expect(query({ returns: "target" })).toBe("MATCH (a:Table)-[:HAS]->(b:Column)\nWHERE b.primaryKey\nRETURN b");
    expect(query({ returns: "both" })).toMatch(/RETURN a, b$/);
    const absent = { ...connection, absent: true };
    // What is not there cannot be returned, whatever was picked before.
    expect(query({ connection: absent, returns: "both", conditions: [where("name", "eq", "t")] })).toBe(
      "MATCH (a:Table)\nWHERE a.name =~ '(?i)t'\n  AND NOT EXISTS { (a)-[:HAS]->(b:Column) WHERE b.primaryKey }\nRETURN a",
    );
    expect(query({ connection: { ...absent, conditions: [] } })).toContain("NOT EXISTS { (a)-[:HAS]->(b:Column) }");
  });

  it("asks again for a number that could be read two ways", () => {
    for (const value of ["1,000", "1,000,000", "1.", "ten"]) {
      expect(build({ conditions: [where("byteLength", "gt", value)] }).issues, value).toEqual([
        { path: "conditions.0.value", code: "numberInvalid" },
      ]);
    }
  });

  it("says what is missing instead of a query", () => {
    expect(build({ kind: null })).toEqual({ query: "", issues: [{ path: "kind", code: "kindRequired" }] });
    const connection = { ...connectionOf("COLUMN", "feeds"), conditions: [where("byteLength", "eq", "ten")] };
    expect(build({ conditions: [where("", "eq"), where("name", "eq", " ")], connection })).toEqual({
      query: "",
      issues: [
        { path: "conditions.0.property", code: "propertyRequired" },
        { path: "conditions.1.value", code: "valueRequired" },
        { path: "connection.conditions.0.value", code: "numberInvalid" },
      ],
    });
    expect(build({ conditions: [where("name", "eq", "x".repeat(2000))] }).issues).toEqual([{ path: "query", code: "queryTooLong" }]);
  });
});

describe("changing one's mind", () => {
  const sized: QueryVocabulary = {
    ...vocabulary,
    labels: [
      { kind: "TABLE", name: "Table", properties: [property("name", "STRING")] },
      { kind: "COLUMN", name: "Column", properties: PROPERTIES },
    ],
  };
  const conditions = [where("name", "eq", "x"), where("byteLength", "gt", "1")];

  it("keeps the conditions that still make sense", () => {
    const guided: GuidedQuery = { kind: "COLUMN", conditions, connection: connectionOf("COLUMN", "feeds"), returns: "both" };
    expect(withKind(guided, "TABLE", sized)).toEqual({ ...EMPTY_GUIDED_QUERY, kind: "TABLE", conditions: [conditions[0]] });

    const connection = { ...connectionOf("COLUMN", "feeds"), conditions, chain: true, absent: true };
    expect(withRelation(connection, "COLUMN", "duplicates", sized)).toEqual({ ...connection, relation: "duplicates" });
    expect(withRelation(connection, "COLUMN", "within", sized)).toEqual({
      ...connection, relation: "within", target: "TABLE", conditions: [conditions[0]], chain: false,
    });
    expect(withTarget(connection, "COLUMN", "TABLE", sized)).toMatchObject({ chain: false, conditions: [conditions[0]] });
  });
});

describe("what the form offers", () => {
  it("fits the operators to the property", () => {
    expect(operatorsOf(property("name", "STRING"))).toContain("contains");
    expect(operatorsOf(property("origin", "STRING", ["COPIED"]))).toEqual(["eq", "neq", "isNull", "isNotNull"]);
    expect(operatorsOf(property("primaryKey", "BOOLEAN"))).toEqual(["eq"]);
    expect(operatorsOf(property("since", "DATE" as GuidedProperty["type"]))).toEqual(["eq", "isNull", "isNotNull"]);
    expect(propertiesOf(vocabulary, "TABLE").map((one) => one.name)).not.toContain("id");
  });

  it("fits the connections to the level", () => {
    expect(relationsOf("DATABASE")).toEqual(["contains"]);
    expect(relationsOf("SCHEMA")).toEqual(["contains", "within"]);
    expect(relationsOf("COLUMN")).not.toContain("contains");
    expect(targetsOf("DATABASE", "contains")).toEqual(["SCHEMA", "TABLE", "COLUMN"]);
    expect(targetsOf("COLUMN", "within")).toEqual(["TABLE", "SCHEMA", "DATABASE"]);
    expect(targetsOf("COLUMN", "feeds")).toEqual(["COLUMN", "TABLE"]);
    expect(canChain("DATABASE", connectionOf("DATABASE", "contains"))).toBe(false);
    expect(canChain("COLUMN", connectionOf("COLUMN", "duplicates"))).toBe(true);
    expect(canChain("COLUMN", { ...connectionOf("COLUMN", "duplicates"), target: "TABLE" })).toBe(false);
  });
});
