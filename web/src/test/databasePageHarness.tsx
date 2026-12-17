import { Route, Routes } from "react-router-dom";
import DatabasePage from "../pages/DatabasePage";
import { classificationRef, database, syncRun } from "./databaseFixtures";
import type { MockRoute } from "./http";
import { renderWithProviders } from "./render";

const TOKEN_KEY = "hypatia.auth.token";
const ROLES_KEY = "hypatia.auth.roles";

export const ASSET = {
  asset: {
    id: 100,
    description: "Invoices and payments.",
    classifications: [classificationRef()],
  },
  keys: [],
  linkCounts: {},
};

export function runsPage(items: unknown[]) {
  return {
    status: 200,
    body: { items, page: 1, pageSize: 10, total: items.length },
  };
}

export function routes(
  extra: MockRoute[] = [],
  db = database(),
  runs: unknown[] = [syncRun()],
): MockRoute[] {
  return [
    ...extra,
    { match: "/api/v1/databases/1", respond: { status: 200, body: db } },
    { match: "/api/v1/assets/100", respond: { status: 200, body: ASSET } },
    { match: "/api/v1/databases/1/sync-runs", respond: runsPage(runs) },
  ];
}

export function renderPage(state?: unknown) {
  return renderWithProviders(
    <Routes>
      <Route path="/databases/:id" element={<DatabasePage />} />
    </Routes>,
    { route: { pathname: "/databases/1", state } as never },
  );
}

export function signIn(admin: boolean) {
  localStorage.setItem(TOKEN_KEY, "fake-token");
  localStorage.setItem(ROLES_KEY, JSON.stringify(admin ? ["ADMIN"] : []));
}
