// Where the signed-in person put the boxes of the graph: their own only, by level.

import { ApiError, buildQuery, jsonRequest, voidRequest } from "./http";
import type { GraphLevel } from "./graph";
import type { components } from "./schema";

type Schemas = components["schemas"];
export type KeptGraphPosition = Schemas["KeptGraphPosition"];

/** The problem `type` of the `409` that says the person keeps as many at the level as may be kept. */
export const GRAPH_POSITION_LIMIT_TYPE = "urn:hypatia:graph-position-limit";

export function getGraphPositions(level: GraphLevel): Promise<Schemas["GraphPositionsResponse"]> {
  return jsonRequest(`/api/v1/graph/positions?${buildQuery({ level })}`);
}

/** At most `GRAPH_POSITIONS_PER_SAVE` at once, each asset once. */
export function keepGraphPositions(level: GraphLevel, positions: ReadonlyArray<Schemas["GraphPosition"]>): Promise<void> {
  return voidRequest("/api/v1/graph/positions", { method: "POST", body: JSON.stringify({ level, positions }) });
}

/** At most `GRAPH_POSITIONS_FORGET_MAX` databases at once. A `404` says nothing was kept there, which is what was asked for. */
export async function forgetGraphPositions(level: GraphLevel, databaseIds: ReadonlyArray<number>): Promise<void> {
  const query = buildQuery({ level, databaseId: databaseIds.map(String) });
  try {
    await voidRequest(`/api/v1/graph/positions?${query}`, { method: "DELETE" });
  } catch (error) {
    if (!(error instanceof ApiError && error.status === 404)) throw error;
  }
}
