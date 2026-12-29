import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { Route, Routes } from "react-router-dom";
import Home from "./Home";
import Suggestions from "./Suggestions";
import { toadieSettings } from "../test/assetFixtures";
import { overview, syncRun } from "../test/databaseFixtures";
import { mockFetch } from "../test/http";
import { renderWithProviders } from "../test/render";

const TOKEN_KEY = "hypatia.auth.token";
const ROLES_KEY = "hypatia.auth.roles";

function renderPage() {
  return renderWithProviders(
    <Routes>
      <Route path="/" element={<Home />} />
      <Route path="/suggestions" element={<Suggestions />} />
    </Routes>,
  );
}

type Answer = { status: number; body: unknown };

// Without `owners` Toadie is not read, and a question about them would find no route.
function serve(body: unknown, status = 200, waiting: Answer = { status: 200, body: pending(0) }, owners?: Answer) {
  vi.stubGlobal(
    "fetch",
    mockFetch([
      { match: "/api/v1/overview", respond: { status, body } },
      { match: "/api/v1/suggestions", respond: waiting },
      { match: "/api/v1/toadie", respond: { status: 200, body: toadieSettings(null, { enabled: owners !== undefined }) } },
      ...(owners ? [{ match: "/api/v1/owner-questions", respond: owners }] : []),
    ]),
  );
}

const asked = (path: string) => vi.mocked(fetch).mock.calls.filter(([url]) => String(url).split("?")[0] === path);

const pending = (total: number) => ({ items: [], page: 1, pageSize: 1, total });

describe("Home page", () => {
  beforeEach(() => {
    localStorage.setItem(TOKEN_KEY, "fake-token");
    localStorage.setItem(ROLES_KEY, JSON.stringify(["ADMIN"]));
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("shows tiles that link to the views, and the annotation shares", async () => {
    serve(overview());
    renderPage();
    // The lists remember their filters, so a tile that shows a total leads to an address that says "no filters".
    expect(await screen.findByRole("link", { name: "Tables" })).toHaveAttribute("href", "/tables?filters=none");
    expect(screen.getByRole("link", { name: "Databases" })).toHaveAttribute("href", "/databases");
    expect(screen.getByRole("link", { name: "Columns" })).toHaveAttribute("href", "/columns?filters=none");
    expect(screen.getByRole("link", { name: "Duplicates" })).toHaveAttribute("href", "/duplicates?filters=none");
    expect(screen.getByText("20")).toBeInTheDocument();
    expect(screen.getByText("50 of 200 (25%)")).toBeInTheDocument();
    expect(screen.getByText("100 of 200 (50%)")).toBeInTheDocument();
    expect(screen.getByRole("progressbar", { name: "Columns with a classification" })).toBeInTheDocument();
  });

  test("shows the tables with an owner beside the described ones, and leads to those without", async () => {
    serve(overview({ ownedTables: 8 }));
    renderPage();
    expect(await screen.findByRole("progressbar", { name: "Tables with an owner" })).toBeInTheDocument();
    expect(screen.getByText("8 of 20 (40%)")).toBeInTheDocument();
    localStorage.setItem("hypatia.viewSettings.tables.filter.q", '"left over"');
    const link = screen.getByRole("link", { name: "Tables without an owner: 12" });
    expect(link).toHaveAttribute("href", "/tables?unowned=true");
    await userEvent.setup().click(link);
    // An address, not storage: what the person remembers for the list is not touched by the click.
    expect(localStorage.getItem("hypatia.viewSettings.tables.filter.q")).toBe('"left over"');
    expect(localStorage.getItem("hypatia.viewSettings.tables.filter.owner")).toBeNull();
  });

  test("when every table has an owner there is nothing to lead to", async () => {
    serve(overview({ ownedTables: 20 }));
    renderPage();
    expect(await screen.findByText("20 of 20 (100%)")).toBeInTheDocument();
    expect(screen.queryByRole("link", { name: /Tables without an owner/ })).not.toBeInTheDocument();
  });

  test("lists classification usage and the latest imports with a link to the database", async () => {
    serve(
      overview({
        recentSyncs: [{ databaseName: "billing", run: syncRun({ databaseId: 5, status: "FAILED", problem: "TIMED_OUT" }) }],
      }),
    );
    renderPage();
    const usage = await screen.findByRole("table", { name: "Classifications in use" });
    expect(within(usage).getByText("GDPR")).toBeInTheDocument();
    const recent = screen.getByRole("table", { name: "Latest imports" });
    expect(within(recent).getByRole("link", { name: "billing" })).toHaveAttribute("href", "/databases/5");
    expect(within(recent).getByText("Failed")).toBeInTheDocument();
    localStorage.setItem("hypatia.viewSettings.columns.filter.q", '"left over"');
    const columns = within(usage).getByRole("link", { name: "9" });
    expect(columns).toHaveAttribute("href", "/columns?classification=gdpr");
    await userEvent.setup().click(columns);
    expect(localStorage.getItem("hypatia.viewSettings.columns.filter.q")).toBe('"left over"');
    expect(localStorage.getItem("hypatia.viewSettings.columns.filter.classification")).toBeNull();
  });

  test("why the latest import failed is reached with the keyboard, not only with the pointer", async () => {
    serve(
      overview({
        recentSyncs: [{ databaseName: "billing", run: syncRun({ databaseId: 5, status: "FAILED", problem: "TIMED_OUT" }) }],
      }),
    );
    renderPage();
    const recent = await screen.findByRole("table", { name: "Latest imports" });
    const badge = within(recent).getByText("Failed").closest<HTMLElement>(".mantine-Badge-root")!;
    expect(badge).toHaveAttribute("tabindex", "0");
    expect(badge).toHaveAccessibleDescription("The server did not answer in time.");
  });

  test("zero shares do not divide by zero, and the removed note pluralises", async () => {
    serve(
      overview({
        counts: { schemas: 1, tables: 1, columns: 0 },
        describedColumns: 0,
        classifiedColumns: 0,
        columnsWithOrigin: 0,
        removed: 1,
        classifications: [],
        recentSyncs: [],
      }),
    );
    renderPage();
    expect(await screen.findAllByText("0 of 0 (0%)")).toHaveLength(3);
    expect(screen.getByText(/1 table or column is gone from its database/)).toBeInTheDocument();
    expect(screen.getByText("No classification is applied yet.")).toBeInTheDocument();
    expect(screen.getByText("Nothing has been imported yet.")).toBeInTheDocument();
  });

  test("with no databases an administrator is pointed at adding one", async () => {
    serve(overview({ databases: 0 }));
    renderPage();
    const add = await screen.findByRole("link", { name: "Add a database" });
    expect(add).toHaveAttribute("href", "/databases");
    expect(screen.queryByRole("link", { name: "Tables" })).not.toBeInTheDocument();
  });

  test("with no databases a regular user is told to ask an administrator", async () => {
    localStorage.setItem(ROLES_KEY, "[]");
    serve(overview({ databases: 0 }));
    renderPage();
    expect(await screen.findByText(/Ask an administrator to add a database/)).toBeInTheDocument();
    expect(screen.queryByRole("link", { name: "Add a database" })).not.toBeInTheDocument();
  });

  test("a failed load is a red alert", async () => {
    serve({}, 500);
    renderPage();
    expect(await screen.findByText("Failed to load the overview")).toBeInTheDocument();
    expect(screen.getByText("Load failed (500)")).toBeInTheDocument();
  });

  test("a tile that shows a total opens the whole list by its address and leaves the remembered filters alone", async () => {
    serve(overview());
    const user = userEvent.setup();
    const kept = "hypatia.viewSettings.databases.filter.q";
    localStorage.setItem(kept, '"keep"');
    for (const [name, view] of [["Tables", "tables"], ["Columns", "columns"], ["Duplicates", "duplicates"]] as const) {
      localStorage.setItem(`hypatia.viewSettings.${view}.filter.q`, '"left over"');
      localStorage.setItem(`hypatia.viewSettings.${view}.filter.databaseId`, "3");
      localStorage.setItem(`hypatia.viewSettings.${view}.paging`, '{"pageSize":40}');
      const { unmount } = renderPage();
      const tile = await screen.findByRole("link", { name });
      expect(tile).toHaveAttribute("href", `/${view}?filters=none`);
      await user.click(tile);
      unmount();
      // Nothing is written by a click: the person's own filters and page size are still there.
      expect(localStorage.getItem(`hypatia.viewSettings.${view}.filter.q`)).toBe('"left over"');
      expect(localStorage.getItem(`hypatia.viewSettings.${view}.filter.databaseId`)).toBe("3");
      expect(localStorage.getItem(`hypatia.viewSettings.${view}.paging`)).toBe('{"pageSize":40}');
    }
    // Another list's filters are not touched.
    expect(localStorage.getItem(kept)).toBe('"keep"');
  });

  test("the removed note counts with the language's grouping", async () => {
    serve(overview({ removed: 12345 }));
    renderPage();
    expect(await screen.findByText(/12,345 tables and columns are gone from their databases/)).toBeInTheDocument();
  });

  describe("the banner of suggestions that wait", () => {
    test("says how many wait and leads to them, by an address that shows what waits, whatever is remembered", async () => {
      const user = userEvent.setup();
      localStorage.setItem("hypatia.viewSettings.suggestions.filter.status", '"REJECTED"');
      localStorage.setItem("hypatia.viewSettings.suggestions.filter.q", '"left over"');
      localStorage.setItem("hypatia.viewSettings.suggestions.paging", '{"pageSize":40}');
      serve(overview(), 200, { status: 200, body: pending(1234) });
      renderPage();
      expect(await screen.findByText("1,234 suggestions from agents are waiting for a decision.")).toBeInTheDocument();
      // A note, not a live region: the count is refetched every minute and must not be read out each time.
      const note = screen.getByRole("note");
      expect(note).toHaveTextContent("waiting for a decision");
      expect(note).not.toHaveAttribute("aria-live");
      expect(screen.queryByRole("status")).not.toBeInTheDocument();
      expect(screen.queryByRole("alert")).not.toBeInTheDocument();
      const review = screen.getByRole("link", { name: "Review them" });
      expect(review).toHaveAttribute("href", "/suggestions?filters=none");
      await user.click(review);
      // The link does not touch what the person remembers for the list.
      expect(localStorage.getItem("hypatia.viewSettings.suggestions.filter.status")).toBe('"REJECTED"');
      expect(localStorage.getItem("hypatia.viewSettings.suggestions.filter.q")).toBe('"left over"');
      expect(localStorage.getItem("hypatia.viewSettings.suggestions.paging")).not.toBeNull();
    });

    test("opens the list ordered by place, never by a decision time that was remembered", async () => {
      const user = userEvent.setup();
      // Last time the list showed what was rejected, newest decision first. The link says "no filters", so the status is the default, and what waits has no decision time.
      localStorage.setItem("hypatia.viewSettings.suggestions.filter.status", '"REJECTED"');
      localStorage.setItem("hypatia.viewSettings.suggestions.paging", '{"sortField":"decidedAt","sortDir":"desc","pageSize":40}');
      serve(overview(), 200, { status: 200, body: pending(3) });
      renderPage();
      await user.click(await screen.findByRole("link", { name: "Review them" }));
      expect(await screen.findByRole("heading", { level: 2, name: "Suggestions" })).toBeInTheDocument();
      const lists = () =>
        vi
          .mocked(fetch)
          .mock.calls.map(([url]) => new URL(String(url), "http://x"))
          .filter((url) => url.pathname === "/api/v1/suggestions" && url.searchParams.get("pageSize") === "40");
      await waitFor(() => expect(lists().length).toBeGreaterThan(0));
      for (const url of lists()) {
        expect(url.searchParams.get("status")).toBe("PENDING");
        expect(url.searchParams.get("sort")).toBe("path");
      }
      // What is remembered is left alone by an address: the person's sort order and status stay until they change something.
      expect(JSON.parse(localStorage.getItem("hypatia.viewSettings.suggestions.paging") ?? "{}")).toMatchObject({ sortField: "decidedAt", sortDir: "desc", pageSize: 40 });
      expect(localStorage.getItem("hypatia.viewSettings.suggestions.filter.status")).toBe('"REJECTED"');
    });

    test("is a sentence in the singular for one", async () => {
      serve(overview(), 200, { status: 200, body: pending(1) });
      renderPage();
      expect(await screen.findByText("1 suggestion from agents is waiting for a decision.")).toBeInTheDocument();
    });

    test("is not there at zero, and does not complain when the count fails", async () => {
      serve(overview());
      renderPage();
      await screen.findByRole("link", { name: "Tables" });
      expect(screen.queryByText(/waiting for a decision/)).not.toBeInTheDocument();
      expect(screen.queryByRole("note")).not.toBeInTheDocument();
      vi.unstubAllGlobals();
      serve(overview(), 200, { status: 500, body: { title: "x" } });
      renderPage();
      await waitFor(() => expect(asked("/api/v1/suggestions")).toHaveLength(1));
      expect(screen.queryByText(/waiting for a decision/)).not.toBeInTheDocument();
      expect(screen.queryByText(/Load failed/)).not.toBeInTheDocument();
    });

    test("shows with an empty catalog too: suggestions are not part of the overview", async () => {
      serve(overview({ databases: 0 }), 200, { status: 200, body: pending(2) });
      renderPage();
      expect(await screen.findByText("2 suggestions from agents are waiting for a decision.")).toBeInTheDocument();
    });
  });

  describe("the banner of owners that wait for a decision", () => {
    test("says how many wait and leads to them, by an address that shows those to decide, whatever is remembered", async () => {
      const user = userEvent.setup();
      localStorage.setItem("hypatia.viewSettings.ownerQuestions.filter.state", '"KEPT"');
      serve(overview(), 200, { status: 200, body: pending(2) }, { status: 200, body: pending(1234) });
      renderPage();
      const text = await screen.findByText("1,234 assets wait for a decision on their owner.");
      const note = text.closest<HTMLElement>('[role="note"]')!;
      expect(note).not.toHaveAttribute("aria-live");
      // Beside the one of the suggestions, each with a link of its own name.
      expect(await screen.findByRole("link", { name: "Review them" })).toBeInTheDocument();
      expect(screen.getAllByRole("note")).toHaveLength(2);
      const decide = within(note).getByRole("link", { name: "Decide on owners" });
      expect(decide).toHaveAttribute("href", "/owner-questions?filters=none");
      await user.click(decide);
      expect(localStorage.getItem("hypatia.viewSettings.ownerQuestions.filter.state")).toBe('"KEPT"');
    });

    test("is a sentence in the singular for one", async () => {
      serve(overview(), 200, undefined, { status: 200, body: pending(1) });
      renderPage();
      expect(await screen.findByText("1 asset waits for a decision on its owner.")).toBeInTheDocument();
    });

    test("is not there at zero, and does not complain when the count fails", async () => {
      for (const owners of [{ status: 200, body: pending(0) }, { status: 500, body: { title: "x" } }]) {
        serve(overview(), 200, undefined, owners);
        const { unmount } = renderPage();
        await screen.findByRole("link", { name: "Tables" });
        await waitFor(() => expect(asked("/api/v1/owner-questions")).toHaveLength(1));
        expect(screen.queryByRole("note")).not.toBeInTheDocument();
        expect(screen.queryByText(/Load failed/)).not.toBeInTheDocument();
        unmount();
        vi.unstubAllGlobals();
      }
    });

    test("is not there where Toadie is not read, and nothing is asked about owners", async () => {
      serve(overview());
      renderPage();
      await screen.findByRole("link", { name: "Tables" });
      await waitFor(() => expect(asked("/api/v1/toadie")).toHaveLength(1));
      expect(screen.queryByRole("note")).not.toBeInTheDocument();
      expect(asked("/api/v1/owner-questions")).toEqual([]);
    });
  });
});
