import type { AssetDetail } from "../api/assets";
import type { Graph, GraphEdge, GraphNode } from "../api/graph";
import type { QueryVocabulary, SavedQuery } from "../api/queries";
import { asset } from "./assetFixtures";

export function graphNode(overrides: Partial<GraphNode> = {}): GraphNode {
  return {
    id: 10,
    kind: "TABLE",
    name: "invoices",
    databaseId: 1,
    databaseName: "billing",
    engine: "POSTGRESQL",
    schemaId: 5,
    schemaName: "public",
    tableId: null,
    tableName: null,
    tableType: "TABLE",
    dataType: null,
    childCount: 3,
    classifications: [],
    owner: null,
    ...overrides,
  };
}

export function graphEdge(overrides: Partial<GraphEdge> = {}): GraphEdge {
  return { sourceId: 10, targetId: 11, kind: "REFERENCES", count: 1, labels: [], ...overrides };
}

export function graph(overrides: Partial<Graph> = {}): Graph {
  return {
    level: "TABLE",
    nodes: [graphNode(), graphNode({ id: 11, name: "customers" })],
    edges: [graphEdge()],
    total: 2,
    truncated: false,
    ...overrides,
  };
}

export function assetDetail(overrides: Partial<AssetDetail["asset"]> = {}): AssetDetail {
  return {
    asset: asset(overrides),
    keys: [],
    linkCounts: { references: 0, referencedBy: 0, derivedFrom: 0, feeds: 0, duplicates: 0 },
  };
}

export function savedQuery(overrides: Partial<SavedQuery> = {}): SavedQuery {
  return {
    id: 1,
    name: "Wide columns",
    visibility: "PRIVATE",
    query: "MATCH (c:Column) RETURN c",
    createdBy: 7,
    createdByName: "Alice Admin",
    createdAt: 1_700_000_000_000,
    updatedAt: 1_700_000_000_000,
    ...overrides,
  };
}

export function vocabulary(overrides: Partial<QueryVocabulary> = {}): QueryVocabulary {
  return {
    labels: [
      {
        name: "Table",
        kind: "TABLE",
        properties: [{ name: "name", type: "STRING", description: "The table name", values: null }],
      },
      {
        name: "Column",
        kind: "COLUMN",
        properties: [{ name: "byteLength", type: "NUMBER", description: "Largest value in bytes", values: null }],
      },
    ],
    relationships: [{ name: "HAS", description: "A table has columns", properties: [] }],
    examples: [{ key: "wide_columns", query: "MATCH (c:Column) WHERE c.byteLength > 100 RETURN c" }],
    ...overrides,
  };
}
