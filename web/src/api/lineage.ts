// Where data comes from and where it goes: the lineage between tables and their columns, told in the direction of the flow.

import { buildQuery, jsonRequest } from "./http";
import type { components } from "./schema";

type Schemas = components["schemas"];
export type Lineage = Schemas["LineageResponse"];
export type LineageTable = Schemas["LineageTable"];
export type LineageColumn = Schemas["LineageColumn"];
export type LineageLink = Schemas["LineageLink"];
export type LineagePaths = Schemas["LineagePathsResponse"];
export type LineagePath = Schemas["LineagePath"];
export type LineagePathStep = Schemas["LineagePathStep"];
export type LineagePathLevel = Schemas["LineagePathLevel"];

/**
 * Without a focus: the whole catalog, or the flows that touch `databaseId`. With one: `upstream` and `downstream` steps around it,
 * and one step further on from each table `upstreamOfId` (its sources) and `downstreamOfId` (its results) names.
 */
export type LineageParams = {
  databaseId?: number;
  focusId?: number;
  upstream?: number;
  downstream?: number;
  upstreamOfId?: number[];
  downstreamOfId?: number[];
};

export function getLineage({ upstreamOfId, downstreamOfId, ...params }: LineageParams): Promise<Lineage> {
  const query = buildQuery({ ...params, upstreamOfId: upstreamOfId?.map(String), downstreamOfId: downstreamOfId?.map(String) });
  return jsonRequest(`/api/v1/lineage?${query}`);
}

/** With no end: every starting point with its end points, over the flows that touch `databaseId` if one is given. */
export type LineagePathParams = { level?: LineagePathLevel; databaseId?: number; fromId?: number; toId?: number };

export function getLineagePaths(params: LineagePathParams): Promise<LineagePaths> {
  return jsonRequest(`/api/v1/lineage/paths?${buildQuery(params)}`);
}
