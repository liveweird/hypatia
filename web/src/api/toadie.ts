// What people say ties an asset to an entity of Toadie, where links into Toadie start, the state of the copy that the server keeps
// of Toadie where reading it is switched on, and the connection an administrator sets for that. The browser itself calls Toadie for
// nothing.

import { ApiError, authedFetch, buildQuery, jsonRequest, safeJson, voidRequest } from "./http";
import type { components } from "./schema";

type Schemas = components["schemas"];
export type ToadieReference = Schemas["ToadieReferenceResponse"];
export type ToadieReferenceKind = Schemas["ToadieReferenceKind"];
export type ToadieReferenceRequest = Schemas["ToadieReferenceRequest"];
export type ToadieUser = Schemas["ToadieUser"];
export type ToadieReferenceTeam = Schemas["ToadieReferenceTeam"];
export type ToadieRelationList = Schemas["ToadieRelationList"];

export type ToadieMatch = Schemas["ToadieMatch"];
export type ToadieMatchPage = Schemas["ToadieMatchPage"];

export type ToadieSettings = Schemas["ToadieSettings"];
export type ToadieReading = Schemas["ToadieReadingState"];
export type ToadieProblem = Schemas["ToadieProblem"];
export type ToadieHold = Schemas["ToadieHold"];
export type ToadieState = Schemas["ToadieState"];
export type ToadieEntityState = Schemas["ToadieEntityState"];
export type ToadieEntitySearch = Schemas["ToadieEntitySearch"];
export type ToadieConnection = Schemas["ToadieConnectionState"];
export type ToadieConnectionRequest = Schemas["ToadieConnectionRequest"];
export type ToadieConnectionTestRequest = Schemas["ToadieConnectionTestRequest"];
export type ToadieConnectionTest = Schemas["ToadieConnectionTestResponse"];

/** The one cache entry of `GET /api/v1/toadie`: the address and the state of reading are two looks at it (`hooks/useToadie*`). */
export const TOADIE_KEY = ["toadie"] as const;

/** The connection, which only an administrator is told. It never holds the key. Not under `TOADIE_KEY`, as below. */
export const TOADIE_CONNECTION_KEY = ["toadieConnection"] as const;

/** The names of the relations in the copy, for the form of the connection. */
export const TOADIE_RELATIONS_KEY = ["toadieRelations"] as const;

/** The problem types of a `409` about reading Toadie (`documentation.yaml`). */
export const TOADIE_NOT_ENABLED = "urn:hypatia:toadie-not-enabled";
export const TOADIE_CONNECTION_UNUSABLE = "urn:hypatia:toadie-connection-unusable";
export const TOADIE_CONNECTION_CHANGED = "urn:hypatia:toadie-connection-changed";

/** Under which the searches of the server's copy are cached, by text. Not under `TOADIE_KEY`, whose prefix "Read now" cancels. */
export const TOADIE_ENTITIES_KEY = ["toadieEntities"] as const;

/** What the server asks to wait when its `429` does not say: the least time it keeps between two readings. */
const ASKING_PAUSE_SECONDS = 10;

/** A "read now" or a connection test asked too soon, with the seconds that the server asks to wait. */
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

/** The seconds that a `429` asks to wait, or 0 when it does not say. */
const retryAfter = (res: Response) => Number(res.headers.get("Retry-After")) || 0;

/** A held-back reading as an administrator saw it: the hold, and the revision of the connection it was read through. */
export type ToadieAcceptance = { accept: ToadieHold; connectionRevision: ToadieReading["connectionRevision"] };

/** ADMIN: starts a reading of Toadie and answers at once; `accepted` is the hold that the administrator saw and accepts. */
export async function refreshToadie(accepted?: ToadieAcceptance): Promise<ToadieSettings> {
  const res = await authedFetch("/api/v1/toadie/refresh", {
    method: "POST",
    body: accepted === undefined ? undefined : JSON.stringify(accepted),
  });
  if (res.status === 429) throw new ToadieTooSoonError(retryAfter(res) || ASKING_PAUSE_SECONDS, await safeJson(res));
  if (!res.ok) throw new ApiError(res.status, await safeJson(res));
  return (await res.json()) as ToadieSettings;
}

/** ADMIN: the connection as stored. */
export function getToadieConnection(): Promise<ToadieConnection> {
  return jsonRequest("/api/v1/toadie/connection");
}

/** ADMIN: saves the connection, on the `revision` that was read. */
export function saveToadieConnection(body: ToadieConnectionRequest): Promise<ToadieConnection> {
  return jsonRequest("/api/v1/toadie/connection", { method: "PUT", body: JSON.stringify(body) });
}

/** ADMIN: the names of the relations that the copy holds, the most frequent first, at most 200. Empty where nothing was read. */
export function listToadieRelations(): Promise<ToadieRelationList> {
  return jsonRequest("/api/v1/toadie/relations");
}

/** ADMIN: asks the Toadie at an address once, and saves nothing. */
export async function testToadieConnection(body: ToadieConnectionTestRequest): Promise<ToadieConnectionTest> {
  const res = await authedFetch("/api/v1/toadie/connection-test", { method: "POST", body: JSON.stringify(body) });
  if (res.status === 429 && retryAfter(res)) throw new ToadieTooSoonError(retryAfter(res), await safeJson(res));
  if (!res.ok) throw new ApiError(res.status, await safeJson(res));
  return (await res.json()) as ToadieConnectionTest;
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

/**
 * The entities of the server's copy that hold `q` in their title, identifier or blueprint; the first ones without it. At most 20.
 * `blueprint` narrows them to that one.
 */
export function searchToadieEntities(q: string, blueprint?: string): Promise<ToadieEntitySearch> {
  return jsonRequest(`/api/v1/toadie/entities?${buildQuery({ q, blueprint })}`);
}
