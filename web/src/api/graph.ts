// The catalog at a glance: totals, and the relationship graph.

import type { AssetFilters, LinkKind } from "./assets";
import { buildQuery, jsonRequest } from "./http";
import type { components } from "./schema";

type Schemas = components["schemas"];
export type Overview = Schemas["OverviewResponse"];
export type Graph = Schemas["GraphResponse"];
export type GraphNode = Schemas["GraphNode"];
export type GraphEdge = Schemas["GraphEdge"];
export type GraphLevel = Schemas["GraphLevel"];
export type SuggestedGraphLinks = Schemas["SuggestedGraphLinks"];
export type SuggestedGraphLine = Schemas["SuggestedGraphLine"];
export const GRAPH_LEVELS: ReadonlyArray<GraphLevel> = ["SCHEMA", "TABLE", "COLUMN"];
/** The contract's neighbourhood depth range. */
export const GRAPH_DEPTHS: ReadonlyArray<number> = [1, 2, 3, 4, 5];

export type GraphParams = AssetFilters & {
  level: GraphLevel;
  focusId?: number;
  depth?: number;
  linkKind?: LinkKind[];
  linkedOnly?: boolean;
  query?: string;
};

export function getGraph(params: GraphParams): Promise<Graph> {
  return jsonRequest(`/api/v1/graph?${buildQuery(params)}`);
}

/**
 * The lines the waiting link suggestions make between these nodes of the graph at `level`: where they run, their kind, add or remove,
 * and how many. Never what was suggested. A read sent as a POST because 500 ids do not fit in an address.
 */
export function getSuggestedGraphLinks(level: GraphLevel, nodeIds: ReadonlyArray<number>, signal?: AbortSignal): Promise<SuggestedGraphLinks> {
  return jsonRequest("/api/v1/graph/suggested-links", { method: "POST", body: JSON.stringify({ level, nodeIds }), signal });
}

export function getOverview(): Promise<Overview> {
  return jsonRequest("/api/v1/overview");
}
