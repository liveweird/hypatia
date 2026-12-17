// What people say ties an asset to an entity of Toadie, and where links into Toadie start. Hypatia never calls Toadie.

import { jsonRequest, voidRequest } from "./http";
import type { components } from "./schema";

type Schemas = components["schemas"];
export type ToadieReference = Schemas["ToadieReferenceResponse"];
export type ToadieReferenceKind = Schemas["ToadieReferenceKind"];
export type ToadieReferenceRequest = Schemas["ToadieReferenceRequest"];

export const TOADIE_REFERENCE_KINDS: ReadonlyArray<ToadieReferenceKind> = ["SAME", "USED_BY"];

export function getToadie(): Promise<Schemas["ToadieSettings"]> {
  return jsonRequest("/api/v1/toadie");
}

export function listToadieReferences(assetId: number): Promise<Schemas["ToadieReferenceList"]> {
  return jsonRequest(`/api/v1/assets/${assetId}/toadie-references`);
}

export function createToadieReference(assetId: number, body: ToadieReferenceRequest): Promise<ToadieReference> {
  return jsonRequest(`/api/v1/assets/${assetId}/toadie-references`, { method: "POST", body: JSON.stringify(body) });
}

export function deleteToadieReference(id: number): Promise<void> {
  return voidRequest(`/api/v1/toadie-references/${id}`, { method: "DELETE" });
}
