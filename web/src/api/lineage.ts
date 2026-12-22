// Where data comes from and where it goes: the lineage between tables and their columns, told in the direction of the flow.

import { buildQuery, jsonRequest } from "./http";
import type { components } from "./schema";

type Schemas = components["schemas"];
export type Lineage = Schemas["LineageResponse"];
export type LineageTable = Schemas["LineageTable"];
export type LineageColumn = Schemas["LineageColumn"];
export type LineageLink = Schemas["LineageLink"];

/** Without a focus: the whole catalog, or the flows that touch `databaseId`. With one: `upstream` and `downstream` steps around it. */
export type LineageParams = { databaseId?: number; focusId?: number; upstream?: number; downstream?: number };

export function getLineage(params: LineageParams): Promise<Lineage> {
  return jsonRequest(`/api/v1/lineage?${buildQuery(params)}`);
}
