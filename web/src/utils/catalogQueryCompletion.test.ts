import { describe, expect, test } from "vitest";
import type { QueryVocabulary } from "../api/queries";
import { queryCompletions } from "./catalogQueryCompletion";

const VOCABULARY: QueryVocabulary = {
  labels: [
    {
      name: "Table",
      kind: "TABLE",
      properties: [
        { name: "name", type: "STRING", description: "", values: null },
        { name: "tableType", type: "STRING", description: "", values: ["TABLE", "VIEW"] },
        { name: "owner", type: "STRING", description: "", values: ["payments-squad", "retail"] },
      ],
    },
    {
      name: "Column",
      kind: "COLUMN",
      properties: [
        { name: "name", type: "STRING", description: "", values: null },
        { name: "byteLength", type: "NUMBER", description: "", values: null },
        { name: "data type", type: "STRING", description: "", values: null },
      ],
    },
  ],
  relationships: [
    { name: "HAS", description: "Contains", properties: [] },
    { name: "REFERENCES", description: "Foreign key", properties: [{ name: "count", type: "NUMBER", description: "", values: null }] },
  ],
  examples: [],
};

const labels = (text: string) => queryCompletions(text, VOCABULARY)?.options.map((o) => o.label);

describe("queryCompletions", () => {
  test("labels after a colon inside a node pattern, filtered by what is typed", () => {
    expect(labels("MATCH (t:")).toEqual(["Table", "Column"]);
    expect(queryCompletions("MATCH (t:Ta", VOCABULARY)).toMatchObject({ from: 9, options: [{ label: "Table" }] });
  });

  test("relationship types inside brackets, also after a pipe", () => {
    expect(labels("MATCH (t:Table)-[:")).toEqual(["HAS", "REFERENCES"]);
    expect(labels("MATCH (t)-[:HAS|R")).toEqual(["REFERENCES"]);
  });

  test("properties after `variable.` come from the variable's own label", () => {
    expect(labels("MATCH (t:Table)-[:HAS]->(c:Column) WHERE c.")).toEqual(["name", "byteLength", "data type"]);
    expect(labels("MATCH (t:Table) WHERE t.")).toEqual(["name", "tableType", "owner"]);
    expect(labels("MATCH (t:Table) WHERE t.ta")).toEqual(["tableType"]);
  });

  test("a name that needs quoting is applied backticked", () => {
    const result = queryCompletions("MATCH (c:Column) WHERE c.dat", VOCABULARY);
    expect(result?.options[0]).toMatchObject({ label: "data type", apply: "`data type`" });
  });

  test("a relationship variable offers the relationship's properties", () => {
    expect(labels("MATCH (a)-[r:REFERENCES]->(b) WHERE r.")).toEqual(["count"]);
  });

  test("a property with few values offers them as string literals after = or <>", () => {
    expect(labels("MATCH (t:Table) WHERE t.tableType = ")).toEqual(["'TABLE'", "'VIEW'"]);
    expect(labels("MATCH (t:Table) WHERE t.tableType <> ")).toEqual(["'TABLE'", "'VIEW'"]);
    expect(labels("MATCH (t:Table) WHERE t.name = ")).toBeUndefined();
  });

  test("the keys of the owners are offered the same way, as they are what the server lists live", () => {
    expect(labels("MATCH (t:Table) WHERE t.owner = ")).toEqual(["'payments-squad'", "'retail'"]);
  });

  test("clause keywords at the start and after a closed pattern", () => {
    expect(labels("")).toEqual(["MATCH", "WHERE", "RETURN", "LIMIT"]);
    expect(labels("MATCH (t:Table) ")).toEqual(["MATCH", "WHERE", "RETURN", "LIMIT"]);
    expect(labels("MATCH (t:Table) RE")).toEqual(["RETURN"]);
  });

  test("operators join the keywords once a word is typed in an expression", () => {
    expect(labels("MATCH (t:Table) WHERE t.name CON")).toEqual(["CONTAINS"]);
    expect(labels("MATCH (t:Table) WHERE t.name = 'a' A")).toEqual(["AND"]);
  });

  test("no keyword is offered while naming a variable inside a pattern, nor in the middle of an expression", () => {
    expect(labels("MATCH (c")).toBeUndefined();
    expect(labels("MATCH (t:Table) WHERE t.name = ")).toBeUndefined();
  });

  test("RETURN offers the variables the patterns bind, and no keyword in the place of one", () => {
    const query = "MATCH (tab:Table)-[r:HAS]->(col:Column)<-[:HAS]-(other) RETURN ";
    expect(labels(query)).toEqual(["tab", "r", "col", "other"]);
    expect(labels(`${query}tab, c`)).toEqual(["col"]);
    expect(labels(`${query}DISTINCT tab, o`)).toEqual(["other"]);
    expect(labels(`${query}tab, col`)).toEqual([]);
    expect(labels(`${query}tab LIM`)).toEqual(["LIMIT"]);
  });

  test("brackets and colons inside a string do not confuse the context", () => {
    expect(labels("MATCH (t:Table) WHERE t.name = 'a(b:c' ")).toBeUndefined();
  });
});
