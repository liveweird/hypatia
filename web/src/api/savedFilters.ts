// The filters of a page that a person keeps under a name (.claude/docs/web/filters-in-the-address.md "Saved filters").

import { buildQuery, jsonRequest, voidRequest } from "./http";
import type { components } from "./schema";

type Schemas = components["schemas"];
export type SavedFilter = Schemas["SavedFilterResponse"];
type SavedFilterRequest = Schemas["SavedFilterRequest"];
export type FilterView = Schemas["FilterView"];
export type FilterVisibility = Schemas["FilterVisibility"];
export type FilterParam = Schemas["FilterParam"];

/** The problem `type` of the `409` that says the person keeps as many on the page as may be kept. */
export const SAVED_FILTER_LIMIT_TYPE = "urn:hypatia:saved-filter-limit";

export const savedFiltersKey = (view: FilterView) => ["savedFilters", view] as const;

const SAVED_FILTERS_PAGE = 100;

function listSavedFiltersPage(view: FilterView, page: number): Promise<Schemas["SavedFilterPage"]> {
  return jsonRequest(`/api/v1/saved-filters?${buildQuery({ view, page, pageSize: SAVED_FILTERS_PAGE, sort: "name" })}`);
}

/**
 * Every saved filter of the page the caller may see, by name: the picker searches them itself, so it reads all pages. Each once: one
 * saved between two pages moves the others on, and the picker takes no value twice.
 */
export async function listSavedFilters(view: FilterView): Promise<SavedFilter[]> {
  const filters = new Map<number, SavedFilter>();
  for (let page = 1, read = 0; ; page += 1) {
    const result = await listSavedFiltersPage(view, page);
    for (const filter of result.items) filters.set(filter.id, filter);
    read += result.items.length;
    if (result.items.length === 0 || read >= result.total) return [...filters.values()];
  }
}

/** The one as it is now, for a change that keeps part of it. */
export function getSavedFilter(id: number): Promise<SavedFilter> {
  return jsonRequest(`/api/v1/saved-filters/${id}`);
}

export function createSavedFilter(body: SavedFilterRequest): Promise<SavedFilter> {
  return jsonRequest("/api/v1/saved-filters", { method: "POST", body: JSON.stringify(body) });
}

export function updateSavedFilter(id: number, body: SavedFilterRequest): Promise<void> {
  return voidRequest(`/api/v1/saved-filters/${id}`, { method: "PUT", body: JSON.stringify(body) });
}

export function deleteSavedFilter(id: number): Promise<void> {
  return voidRequest(`/api/v1/saved-filters/${id}`, { method: "DELETE" });
}
