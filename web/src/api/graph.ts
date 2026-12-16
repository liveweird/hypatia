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

export function getOverview(): Promise<Overview> {
  return jsonRequest("/api/v1/overview");
}
