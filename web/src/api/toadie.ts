// What people say ties an asset to an entity of Toadie, where links into Toadie start, and the state of the copy that the server keeps
// of Toadie where it is set to read it. The browser itself calls Toadie for nothing.

import { ApiError, authedFetch, buildQuery, jsonRequest, safeJson, voidRequest } from "./http";
import type { components } from "./schema";

type Schemas = components["schemas"];
export type ToadieReference = Schemas["ToadieReferenceResponse"];
export type ToadieReferenceKind = Schemas["ToadieReferenceKind"];
export type ToadieReferenceRequest = Schemas["ToadieReferenceRequest"];

export type ToadieMatch = Schemas["ToadieMatch"];
export type ToadieMatchPage = Schemas["ToadieMatchPage"];

export type ToadieSettings = Schemas["ToadieSettings"];
export type ToadieReading = Schemas["ToadieReadingState"];
export type ToadieProblem = Schemas["ToadieProblem"];
export type ToadieHold = Schemas["ToadieHold"];
export type ToadieState = Schemas["ToadieState"];
export type ToadieEntityState = Schemas["ToadieEntityState"];
export type ToadieEntitySearch = Schemas["ToadieEntitySearch"];

/** The one cache entry of `GET /api/v1/toadie`: the address and the state of reading are two looks at it (`hooks/useToadie*`). */
export const TOADIE_KEY = ["toadie"] as const;

/** Under which the searches of the server's copy are cached, by text. Not under `TOADIE_KEY`, whose prefix "Read now" cancels. */
export const TOADIE_ENTITIES_KEY = ["toadieEntities"] as const;

/** What the server asks to wait when its `429` does not say: the least time it keeps between two readings. */
const ASKING_PAUSE_SECONDS = 10;

/** A "read now" asked too soon after the last one, with the seconds that the server asks to wait. */
export class ToadieTooSoonError extends ApiError {
  readonly retryAfterSeconds: number;
  constructor(retryAfterSeconds: number, body: unknown) {
    super(429, body);
    this.retryAfterSeconds = retryAfterSeconds;
  }
}

export const TOADIE_REFERENCE_KINDS: ReadonlyArray<ToadieReferenceKind> = ["SAME", "USED_BY"];

/** What the lists and the graph filter by: any reference in effect, one of a kind, or none. A reference on a database or schema counts below it. */
export type ToadieLinkFilter = Schemas["ToadieLinkFilter"];
export const TOADIE_LINK_FILTERS: ReadonlyArray<ToadieLinkFilter> = ["ANY", "SAME", "USED_BY", "NONE"];

export function getToadie(): Promise<ToadieSettings> {
  return jsonRequest("/api/v1/toadie");
}

/** ADMIN: starts a reading of Toadie and answers at once; `accept` is the hold that the administrator saw and accepts. */
export async function refreshToadie(accept?: ToadieHold): Promise<ToadieSettings> {
  const res = await authedFetch("/api/v1/toadie/refresh", {
    method: "POST",
    body: accept === undefined ? undefined : JSON.stringify({ accept }),
  });
  if (res.status === 429) {
    throw new ToadieTooSoonError(Number(res.headers.get("Retry-After")) || ASKING_PAUSE_SECONDS, await safeJson(res));
  }
  if (!res.ok) throw new ApiError(res.status, await safeJson(res));
  return (await res.json()) as ToadieSettings;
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

/** The entities of the server's copy that hold `q` in their title, identifier or blueprint; the first ones without it. At most 20. */
export function searchToadieEntities(q: string): Promise<ToadieEntitySearch> {
  return jsonRequest(`/api/v1/toadie/entities?${buildQuery({ q })}`);
}
