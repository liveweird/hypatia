// The catalog query language and saved queries.

import type { AssetPage } from "./assets";
import { buildQuery, jsonRequest, voidRequest } from "./http";
import type { components } from "./schema";

type Schemas = components["schemas"];
export type QueryVocabulary = Schemas["QueryVocabulary"];
export type QueryCheck = Schemas["QueryCheckResponse"];
export type SavedQuery = Schemas["SavedQueryResponse"];
export type SavedQueryRequest = Schemas["SavedQueryRequest"];
export type QueryVisibility = Schemas["QueryVisibility"];

export const MAX_QUERY_LENGTH = 2000;

/** The one query key of the vocabulary: it carries the live classification keys, so a classification change refreshes it. */
export const QUERY_VOCABULARY_KEY = ["queries", "vocabulary"] as const;

/** A refused query answers 400 with `diagnostics` on the problem body. */
export function runQuery(query: string, page: number, pageSize: number): Promise<AssetPage> {
  return jsonRequest("/api/v1/query", { method: "POST", body: JSON.stringify({ query, page, pageSize }) });
}

export function checkQuery(query: string): Promise<QueryCheck> {
  return jsonRequest("/api/v1/query/check", { method: "POST", body: JSON.stringify({ query }) });
}

export function getQueryVocabulary(): Promise<QueryVocabulary> {
  return jsonRequest("/api/v1/query/vocabulary");
}

const SAVED_QUERIES_PAGE = 100;

function listSavedQueriesPage(page: number): Promise<Schemas["SavedQueryPage"]> {
  return jsonRequest(`/api/v1/saved-queries?${buildQuery({ page, pageSize: SAVED_QUERIES_PAGE, sort: "name" })}`);
}

/** Every saved query the caller may see, by name: the endpoint has no text filter, so the picker reads all its pages. */
export async function listSavedQueries(): Promise<SavedQuery[]> {
  const queries: SavedQuery[] = [];
  for (let page = 1; ; page += 1) {
    const result = await listSavedQueriesPage(page);
    queries.push(...result.items);
    if (result.items.length === 0 || queries.length >= result.total) return queries;
  }
}

export function createSavedQuery(body: SavedQueryRequest): Promise<SavedQuery> {
  return jsonRequest("/api/v1/saved-queries", { method: "POST", body: JSON.stringify(body) });
}

export function updateSavedQuery(id: number, body: SavedQueryRequest): Promise<void> {
  return voidRequest(`/api/v1/saved-queries/${id}`, { method: "PUT", body: JSON.stringify(body) });
}

export function deleteSavedQuery(id: number): Promise<void> {
  return voidRequest(`/api/v1/saved-queries/${id}`, { method: "DELETE" });
}
