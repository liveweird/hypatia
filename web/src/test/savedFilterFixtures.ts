import type { FilterParam, SavedFilter } from "../api/savedFilters";
import { jsonResponse, type MockRoute } from "./http";

/** The parameters of an address, as a saved filter keeps them. */
export const filterParams = (search: string): FilterParam[] => [...new URLSearchParams(search)].map(([name, value]) => ({ name, value }));

export function savedFilter(overrides: Partial<SavedFilter> = {}): SavedFilter {
  return {
    id: 1,
    name: "Billing",
    visibility: "PRIVATE",
    view: "TABLES",
    params: filterParams("q=bill&sort=path"),
    createdBy: 1,
    createdByName: "Ada",
    createdAt: 1,
    updatedAt: 1,
    ...overrides,
  };
}

/** The saved filters of a server, in memory: what is created, changed and deleted is what is listed next. The caller is user 1. */
export function savedFilterRoutes(initial: SavedFilter[] = []): MockRoute[] {
  let items = [...initial];
  const idOf = (url: string) => Number(url.split("/").at(-1));
  const bodyOf = (init?: RequestInit) => JSON.parse(String(init?.body)) as Pick<SavedFilter, "name" | "visibility" | "view" | "params">;
  return [
    {
      match: "/api/v1/saved-filters",
      respond: (url) => {
        const view = new URL(url, "http://x").searchParams.get("view");
        const listed = items.filter((item) => item.view === view);
        return jsonResponse(200, { items: listed, page: 1, pageSize: 100, total: listed.length });
      },
    },
    {
      method: "POST",
      match: "/api/v1/saved-filters",
      respond: (_url, init) => {
        const created = savedFilter({ ...bodyOf(init), id: 100 + items.length });
        items = [...items, created];
        return jsonResponse(201, created);
      },
    },
    {
      match: /\/api\/v1\/saved-filters\/\d+$/,
      respond: (url) => {
        const found = items.find((item) => item.id === idOf(url));
        return found ? jsonResponse(200, found) : jsonResponse(404, { status: 404, title: "Not Found" });
      },
    },
    {
      method: "PUT",
      match: /\/api\/v1\/saved-filters\/\d+$/,
      respond: (url, init) => {
        items = items.map((item) => (item.id === idOf(url) ? { ...item, ...bodyOf(init) } : item));
        return new Response(null, { status: 204 });
      },
    },
    {
      method: "DELETE",
      match: /\/api\/v1\/saved-filters\/\d+$/,
      respond: (url) => {
        items = items.filter((item) => item.id !== idOf(url));
        return new Response(null, { status: 204 });
      },
    },
  ];
}
