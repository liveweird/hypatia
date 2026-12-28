// The results to check across the catalog and the decisions that a result does not need a classification of its source
// (`.claude/docs/catalog-model.md` "Results to check").

import { buildQuery, jsonRequest, voidRequest } from "./http";
import type { components } from "./schema";

type Schemas = components["schemas"];
export type LineageCheck = Schemas["LineageCheck"];
/** Which end of the flows a column is, on its page. */
export type LineageCheckRole = Schemas["LineageCheckRole"];
type LineageCheckState = Schemas["LineageCheckState"];

/** What is to check (the default), what a person has decided about, or the decisions that say nothing now. */
export const LINEAGE_CHECK_STATES = ["TO_CHECK", "EXEMPT", "SILENT"] as const satisfies readonly LineageCheckState[];

export type LineageCheckParams = {
  page?: number;
  pageSize?: number;
  classification?: string;
  databaseId?: number;
  state?: LineageCheckState;
};

/** Over when the last read of the list that was asked for is. */
let lastRead: Promise<unknown> = Promise.resolve();

/**
 * One read of the list at a time for this browser. The server answers only a few at once for everybody, and goes on with one that
 * nobody waits for any more: so a read under way is not aborted, the next waits for it, however it ends, and is not sent at all if
 * [signal] says by then that nobody wants it.
 */
export function listLineageChecks(params: LineageCheckParams, signal?: AbortSignal): Promise<Schemas["LineageCheckPage"]> {
  const read = lastRead.then(() => {
    if (signal?.aborted) throw new DOMException("Overtaken before it was sent", "AbortError");
    return jsonRequest<Schemas["LineageCheckPage"]>(`/api/v1/lineage/checks?${buildQuery(params)}`);
  });
  lastRead = read.catch(() => undefined);
  return read;
}

/**
 * What is to check, and what was decided, for one column as the result of its flows, or for the results of the flows that start at
 * it. A read of its own, not queued behind those of the list.
 */
export function listAssetLineageChecks(id: number, as: LineageCheckRole): Promise<Schemas["AssetLineageChecks"]> {
  return jsonRequest(`/api/v1/assets/${id}/lineage-checks?${buildQuery({ as })}`);
}

export function createLineageExemption(body: Schemas["LineageExemptionRequest"]): Promise<Schemas["LineageExemptionResponse"]> {
  return jsonRequest("/api/v1/lineage/exemptions", { method: "POST", body: JSON.stringify(body) });
}

export function getLineageExemption(id: number): Promise<Schemas["LineageExemptionResponse"]> {
  return jsonRequest(`/api/v1/lineage/exemptions/${id}`);
}

/**
 * Takes a decision back. `onlySilent` is for clearing one that was seen as saying nothing: one that applies again is a `409` and
 * stays.
 */
export function deleteLineageExemption(id: number, onlySilent = false): Promise<void> {
  return voidRequest(`/api/v1/lineage/exemptions/${id}${onlySilent ? "?onlySilent=true" : ""}`, { method: "DELETE" });
}
