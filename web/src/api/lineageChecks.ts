// The decisions that a result does not need a classification of its source (`.claude/docs/catalog-model.md` "Results to check").

import { jsonRequest, voidRequest } from "./http";
import type { components } from "./schema";

type Schemas = components["schemas"];

export function createLineageExemption(body: Schemas["LineageExemptionRequest"]): Promise<Schemas["LineageExemptionResponse"]> {
  return jsonRequest("/api/v1/lineage/exemptions", { method: "POST", body: JSON.stringify(body) });
}

export function getLineageExemption(id: number): Promise<Schemas["LineageExemptionResponse"]> {
  return jsonRequest(`/api/v1/lineage/exemptions/${id}`);
}

export function deleteLineageExemption(id: number): Promise<void> {
  return voidRequest(`/api/v1/lineage/exemptions/${id}`, { method: "DELETE" });
}
