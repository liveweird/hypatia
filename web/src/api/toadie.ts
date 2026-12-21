// What people say ties an asset to an entity of Toadie, and where links into Toadie start. Hypatia never calls Toadie.

import { buildQuery, jsonRequest, voidRequest } from "./http";
import type { components } from "./schema";

type Schemas = components["schemas"];
export type ToadieReference = Schemas["ToadieReferenceResponse"];
export type ToadieReferenceKind = Schemas["ToadieReferenceKind"];
export type ToadieReferenceRequest = Schemas["ToadieReferenceRequest"];

export type ToadieMatch = Schemas["ToadieMatch"];
export type ToadieMatchPage = Schemas["ToadieMatchPage"];

export const TOADIE_REFERENCE_KINDS: ReadonlyArray<ToadieReferenceKind> = ["SAME", "USED_BY"];

/** What the lists and the graph filter by: any reference in effect, one of a kind, or none. A reference on a database or schema counts below it. */
export type ToadieLinkFilter = Schemas["ToadieLinkFilter"];
export const TOADIE_LINK_FILTERS: ReadonlyArray<ToadieLinkFilter> = ["ANY", "SAME", "USED_BY", "NONE"];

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

/**
 * What is linked to one entity of Toadie. The two keys go as query VALUES, never as path segments: an identifier may hold a slash,
 * a plus or a colon, and `buildQuery` (`URLSearchParams`) encodes each exactly once.
 */
export function listToadieMatches(params: { blueprint: string; identifier: string; page: number; pageSize: number }): Promise<ToadieMatchPage> {
  return jsonRequest(`/api/v1/toadie-references?${buildQuery(params)}`);
}
