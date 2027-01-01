import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { QueryClient } from "@tanstack/react-query";
import { act, renderWithRouter, screen, waitFor, within } from "../test/render";
import { Link } from "react-router-dom";
import Columns from "./Columns";
import Duplicates from "./Duplicates";
import Explorer from "./Explorer";
import Graph from "./Graph";
import Lineage from "./Lineage";
import Tables from "./Tables";
import { asset, ownerEntry, page } from "../test/assetFixtures";
import { classification, database } from "../test/databaseFixtures";
import { assetDetail, graph } from "../test/graphFixtures";
import { shopLineage, shopLineagePaths } from "../test/lineageFixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";

vi.mock("@xyflow/react", () => import("../test/reactFlowStub"));

// Filters and sort order in the address of the lists, the explorer, the graph and the duplicates: what opens, what is remembered,
// what is left out. The suggestions have their own file (the names of their pins).

const KEY = "hypatia.viewSettings";
const remember = (name: string, value: unknown) => localStorage.setItem(`${KEY}.${name}`, JSON.stringify(value));
const stored = (name: string) => localStorage.getItem(`${KEY}.${name}`);

const invoices = asset({ id: 10, name: "invoices" });

function serve(extra: MockRoute[] = []) {
  const fetchMock = mockFetch([
    ...extra,
    { match: /\/api\/v1\/assets\?.*kind=SCHEMA/, respond: () => jsonResponse(200, page([asset({ id: 5, kind: "SCHEMA", name: "public" })])) },
    { match: "/api/v1/assets", respond: () => jsonResponse(200, page([invoices])) },
    { match: "/api/v1/assets/10", respond: { status: 200, body: assetDetail({ id: 10, kind: "TABLE", name: "invoices" }) } },
    { match: "/api/v1/databases", respond: () => jsonResponse(200, page([database()])) },
    { match: "/api/v1/classifications", respond: { status: 200, body: { items: [classification()] } } },
    { match: "/api/v1/owners", respond: { status: 200, body: { items: [ownerEntry()] } } },
    { match: "/api/v1/suggestions/counts", respond: { status: 200, body: { items: [] } } },
    { match: "/api/v1/graph/positions", respond: { status: 200, body: { level: "TABLE", positions: [] } } },
    { match: "/api/v1/graph", respond: () => jsonResponse(200, graph()) },
    { match: "/api/v1/lineage", respond: () => jsonResponse(200, shopLineage()) },
    { match: "/api/v1/lineage/paths", respond: () => jsonResponse(200, shopLineagePaths()) },
    { match: "/api/v1/duplicate-candidates", respond: () => jsonResponse(200, page([])) },
    { match: "/api/v1/search", respond: () => jsonResponse(200, page([])) },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}

const calls = (fetchMock: ReturnType<typeof serve>, path: string) =>
  fetchMock.mock.calls
    .map(([url]) => new URL(String(url), "http://x"))
    .filter((url) => url.pathname === path)
    .map((url) => url.searchParams);
const last = (fetchMock: ReturnType<typeof serve>, path = "/api/v1/assets") => calls(fetchMock, path).filter((query) => query.get("kind") !== "SCHEMA").at(-1)!;

const ROUTES = [
  { path: "/tables", element: <><Tables /><Link to="/tables?origin=API_IMPORT">link to API imports</Link></> },
  { path: "/columns", element: <Columns /> },
  { path: "/explorer", element: <Explorer /> },
  { path: "/graph", element: <Graph /> },
  { path: "/lineage", element: <Lineage /> },
  { path: "/duplicates", element: <Duplicates /> },
];

const clipboard = (writeText: (text: string) => Promise<void>) => Object.defineProperty(navigator, "clipboard", { configurable: true, value: { writeText } });

describe("filters in the address", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
    Object.defineProperty(navigator, "clipboard", { configurable: true, value: undefined });
  });

  describe("Tables and Columns", () => {
    test("an address with filters shows exactly those, whatever is remembered, and does not overwrite what is remembered", async () => {
      remember("tables.filter.q", "mine");
      remember("tables.filter.origin", "MANUAL_INPUT");
      remember("tables.paging", { sortField: "name", sortDir: "desc", pageSize: 40 });
      const fetchMock = serve();
      renderWithRouter(ROUTES, { entries: ["/tables?databaseId=1&tableType=VIEW&sort=-rowEstimate&page=4"] });
      await screen.findByText("invoices");
      const query = last(fetchMock);
      expect(query.get("databaseId")).toBe("1");
      expect(query.get("tableType")).toBe("VIEW");
      expect(query.get("sort")).toBe("-rowEstimate");
      expect(query.has("q")).toBe(false);
      expect(query.has("origin")).toBe(false);
      expect(screen.getByRole("button", { name: /Filters/ })).toHaveTextContent("2");
      // What the link says is not what is remembered, and opening it did not change that.
      expect(stored("tables.filter.q")).toBe('"mine"');
      expect(stored("tables.filter.origin")).toBe('"MANUAL_INPUT"');
      expect(JSON.parse(stored("tables.paging") ?? "{}")).toEqual({ sortField: "name", sortDir: "desc", pageSize: 40 });
    });

    test("then a change of a filter makes what is on screen what is remembered, and the address follows", async () => {
      remember("tables.filter.q", "mine");
      const user = userEvent.setup();
      const fetchMock = serve();
      const { router } = renderWithRouter(ROUTES, { entries: ["/tables?databaseId=1"] });
      await screen.findByText("invoices");
      await user.click(screen.getByRole("button", { name: /Filters/ }));
      await user.click(screen.getByRole("combobox", { name: "Origin" }));
      await user.click(await screen.findByRole("option", { name: "Manual input" }));
      await waitFor(() => expect(last(fetchMock).get("origin")).toBe("MANUAL_INPUT"));
      expect(last(fetchMock).get("databaseId")).toBe("1");
      expect(router.state.location.search).toBe("?databaseId=1&origin=MANUAL_INPUT");
      expect(stored("tables.filter.databaseId")).toBe("1");
      expect(stored("tables.filter.origin")).toBe('"MANUAL_INPUT"');
      // What the link did not have is what is remembered now: the old text is not on the screen, so it is not kept.
      expect(stored("tables.filter.q")).toBe('""');
    });

    test("a sort click on an opened link leaves what is remembered and the note alone, and a filter changed then takes over", async () => {
      remember("tables.filter.q", "mine");
      remember("tables.filter.origin", "MANUAL_INPUT");
      const user = userEvent.setup();
      const fetchMock = serve();
      const { router } = renderWithRouter(ROUTES, { entries: ["/tables?databaseId=1&tableType=nonsense"] });
      await screen.findByText("invoices");
      expect(await screen.findByRole("note")).toBeInTheDocument();
      await user.click(screen.getByRole("button", { name: /^Name/ }));
      await waitFor(() => expect(last(fetchMock).get("sort")).toBe("name"));
      expect(last(fetchMock).get("databaseId")).toBe("1");
      expect(router.state.location.search).toContain("sort=name");
      expect(stored("tables.filter.q")).toBe('"mine"');
      expect(stored("tables.filter.origin")).toBe('"MANUAL_INPUT"');
      expect(stored("tables.filter.databaseId")).toBeNull();
      expect(JSON.parse(stored("tables.paging") ?? "{}")).toMatchObject({ sortField: "name", sortDir: "asc" });
      expect(screen.getByRole("note")).toBeInTheDocument();
      await user.click(screen.getByRole("button", { name: /Filters/ }));
      await user.click(screen.getByRole("combobox", { name: "Origin" }));
      await user.click(await screen.findByRole("option", { name: "Import via API" }));
      await waitFor(() => expect(stored("tables.filter.databaseId")).toBe("1"));
      expect(screen.queryByRole("note")).not.toBeInTheDocument();
    });

    test("a link with filters against a remembered sort order shows that order, and writes nothing", async () => {
      remember("tables.paging", { sortField: "name", sortDir: "desc", pageSize: 40 });
      const fetchMock = serve();
      const { router } = renderWithRouter(ROUTES, { entries: ["/tables?databaseId=1"] });
      await screen.findByText("invoices");
      expect(last(fetchMock).get("sort")).toBe("-name");
      expect(last(fetchMock).get("pageSize")).toBe("40");
      await waitFor(() => expect(router.state.location.search).toBe("?databaseId=1&sort=-name"));
      expect(JSON.parse(stored("tables.paging") ?? "{}")).toEqual({ sortField: "name", sortDir: "desc", pageSize: 40 });
    });

    test("a classification and \"not classified\" are one filter on the button", async () => {
      serve();
      renderWithRouter(ROUTES, { entries: ["/tables?unclassified=true&classification=gdpr"] });
      await screen.findByText("invoices");
      expect(screen.getByRole("button", { name: /Filters/ })).toHaveTextContent("1");
    });

    test("without a filter in the address the page opens with what is remembered, and the address follows it", async () => {
      remember("columns.filter.dataType", "int");
      remember("columns.filter.state", "REMOVED");
      const fetchMock = serve();
      const { router } = renderWithRouter(ROUTES, { entries: ["/columns?page=2"] });
      await screen.findByText("invoices");
      await waitFor(() => expect(router.state.location.search).toBe("?page=2&state=REMOVED&dataType=int"));
      expect(last(fetchMock).get("dataType")).toBe("int");
      expect(last(fetchMock).get("state")).toBe("REMOVED");
    });

    test("a link that says there are no filters opens the list unfiltered for somebody who remembers some", async () => {
      remember("tables.filter.q", "mine");
      remember("tables.filter.waitingSuggestions", "yes");
      const fetchMock = serve();
      renderWithRouter(ROUTES, { entries: ["/tables?filters=none"] });
      await screen.findByText("invoices");
      const query = last(fetchMock);
      expect(query.has("q")).toBe(false);
      expect(query.has("hasWaitingSuggestions")).toBe(false);
      expect(screen.getByRole("button", { name: /Filters/ })).not.toHaveTextContent(/\d/);
      expect(stored("tables.filter.q")).toBe('"mine"');
      expect(stored("tables.filter.waitingSuggestions")).toBe('"yes"');
    });

    test("back, forward and a link inside the page to another address of it show that address, and the page is the first again", async () => {
      remember("tables.filter.q", "mine");
      const user = userEvent.setup();
      const fetchMock = serve();
      const { router } = renderWithRouter(ROUTES, { entries: ["/tables"] });
      await screen.findByText("invoices");
      await waitFor(() => expect(last(fetchMock).get("q")).toBe("mine"));
      await user.click(screen.getByRole("link", { name: "link to API imports" }));
      await waitFor(() => expect(last(fetchMock).get("origin")).toBe("API_IMPORT"));
      expect(last(fetchMock).has("q")).toBe(false);
      expect(last(fetchMock).get("page")).toBe("1");
      // Nothing that was remembered went anywhere.
      expect(stored("tables.filter.q")).toBe('"mine"');
      await act(async () => {
        await router.navigate(-1);
      });
      await waitFor(() => expect(last(fetchMock).get("q")).toBe("mine"));
      expect(last(fetchMock).has("origin")).toBe(false);
      await user.click(screen.getByRole("button", { name: /Filters/ }));
      expect(screen.getByRole("textbox", { name: "Name or description" })).toHaveValue("mine");
      await act(async () => {
        await router.navigate(1);
      });
      await waitFor(() => expect(last(fetchMock).get("origin")).toBe("API_IMPORT"));
      expect(screen.getByRole("textbox", { name: "Name or description" })).toHaveValue("");
    });

    test("the number of the page and its size are not in the address, and a filter changed puts the list on its first page", async () => {
      const user = userEvent.setup();
      const fetchMock = serve();
      const { router } = renderWithRouter(ROUTES, { entries: ["/tables"] });
      await screen.findByText("invoices");
      await user.click(screen.getByRole("button", { name: /Filters/ }));
      await user.click(screen.getByRole("combobox", { name: "Origin" }));
      await user.click(await screen.findByRole("option", { name: "Manual input" }));
      await waitFor(() => expect(last(fetchMock).get("origin")).toBe("MANUAL_INPUT"));
      expect(router.state.location.search).not.toMatch(/page/i);
      expect(last(fetchMock).get("page")).toBe("1");
    });

    test.each([
      ["a database that is not a number", "/tables?databaseId=abc"],
      ["a word of a list that is not in it", "/tables?origin=NOWHERE"],
      ["a schema without its database", "/tables?schemaId=5"],
      ["a text longer than the contract allows", `/tables?q=${"x".repeat(201)}`],
    ])("%s is left out, with one note, and never reaches the server", async (_, address) => {
      const fetchMock = serve();
      renderWithRouter(ROUTES, { entries: [address] });
      await screen.findByText("invoices");
      expect(await screen.findByRole("note")).toHaveTextContent("Part of the link you opened no longer applies, so it was left out.");
      expect(screen.getAllByRole("note")).toHaveLength(1);
      for (const query of calls(fetchMock, "/api/v1/assets")) {
        for (const name of ["databaseId", "schemaId", "origin", "q"]) expect(query.has(name)).toBe(false);
      }
      await userEvent.setup().click(screen.getByRole("button", { name: "Dismiss this note" }));
      expect(screen.queryByRole("note")).not.toBeInTheDocument();
    });

    test("a database, a schema and a classification that no longer exist are left out, with the note, and nothing remembered changes", async () => {
      remember("tables.filter.q", "mine");
      const fetchMock = serve();
      const { router } = renderWithRouter(ROUTES, { entries: ["/tables?databaseId=99&classification=gone&classification=gdpr"] });
      await screen.findByText("invoices");
      expect(await screen.findByRole("note")).toBeInTheDocument();
      await waitFor(() => expect(router.state.location.search).toBe("?classification=gdpr"));
      await waitFor(() => expect(last(fetchMock).has("databaseId")).toBe(false));
      expect(last(fetchMock).getAll("classification")).toEqual(["gdpr"]);
      expect(stored("tables.filter.q")).toBe('"mine"');
      expect(stored("tables.filter.databaseId")).toBeNull();
    });

    test("a database, a classification and an owner that the catalog got since the lists were cached are kept", async () => {
      const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
      const old = Date.now() - 60_000;
      queryClient.setQueryData(["databases", "options"], { ...page([database()]), total: 1 }, { updatedAt: old });
      queryClient.setQueryData(["classifications"], [classification()], { updatedAt: old });
      queryClient.setQueryData(["owners"], [], { updatedAt: old });
      const fetchMock = serve([
        { match: "/api/v1/classifications", respond: { status: 200, body: { items: [classification(), classification({ id: 2, key: "fresh-key", name: "Fresh" })] } } },
        { match: "/api/v1/owners", respond: { status: 200, body: { items: [ownerEntry({ id: 4, key: "fresh-owner", name: "Fresh owner" })] } } },
        { match: "/api/v1/databases", respond: () => jsonResponse(200, page([database(), database({ id: 2, name: "shipping" })])) },
      ]);
      const { router } = renderWithRouter(ROUTES, { entries: ["/tables?databaseId=2&classification=fresh-key&owner=fresh-owner"], queryClient });
      await screen.findByText("invoices");
      await new Promise((resolve) => setTimeout(resolve, 100));
      expect(screen.queryByRole("note")).not.toBeInTheDocument();
      expect(router.state.location.search).toBe("?databaseId=2&classification=fresh-key&owner=fresh-owner");
      expect(last(fetchMock).get("databaseId")).toBe("2");
      expect(last(fetchMock).getAll("classification")).toEqual(["fresh-key"]);
      expect(last(fetchMock).getAll("owner")).toEqual(["fresh-owner"]);
    });

    test("what the person picks from the lists on screen is not looked up again: no list is fetched twice for a pick", async () => {
      const user = userEvent.setup();
      const fetchMock = serve([
        { match: "/api/v1/databases", respond: () => jsonResponse(200, page([database(), database({ id: 2, name: "shipping" })])) },
      ]);
      renderWithRouter(ROUTES, { entries: ["/tables"] });
      await screen.findByText("invoices");
      await user.click(screen.getByRole("button", { name: /Filters/ }));
      const databaseLists = () => calls(fetchMock, "/api/v1/databases").length;
      const schemaLists = () => fetchMock.mock.calls.filter(([url]) => /\/api\/v1\/assets\?.*kind=SCHEMA/.test(String(url))).length;
      const before = databaseLists();
      await user.click(screen.getByRole("combobox", { name: "Database" }));
      await user.click(await screen.findByRole("option", { name: "shipping" }));
      await waitFor(() => expect(last(fetchMock).get("databaseId")).toBe("2"));
      await user.click(await screen.findByRole("combobox", { name: "Schema" }));
      await user.click(await screen.findByRole("option", { name: "public" }));
      await waitFor(() => expect(last(fetchMock).get("schemaId")).toBe("5"));
      await new Promise((resolve) => setTimeout(resolve, 100));
      expect(databaseLists()).toBe(before);
      // The list of schemas of the database that was picked is fetched once, when the database is picked, and not again for the schema.
      expect(schemaLists()).toBe(1);
    });

    test("a list of databases that cannot be loaded leaves the database of the link where it is", async () => {
      const fetchMock = serve([{ match: "/api/v1/databases", respond: () => jsonResponse(500, { title: "Boom", status: 500 }) }]);
      const { router } = renderWithRouter(ROUTES, { entries: ["/tables?databaseId=99"] });
      await screen.findByText("invoices");
      await new Promise((resolve) => setTimeout(resolve, 100));
      expect(screen.queryByRole("note")).not.toBeInTheDocument();
      expect(router.state.location.search).toBe("?databaseId=99");
      expect(last(fetchMock).get("databaseId")).toBe("99");
    });

    test("an owner that does not exist is left out as well, and one that does is kept", async () => {
      const fetchMock = serve();
      const { router } = renderWithRouter(ROUTES, { entries: ["/tables?owner=nobody"] });
      await screen.findByText("invoices");
      await waitFor(() => expect(router.state.location.search).toBe(""));
      expect(await screen.findByRole("note")).toBeInTheDocument();
      await waitFor(() => expect(last(fetchMock).has("owner")).toBe(false));
    });

    test("an owner that exists, and the owners nobody has, are asked for as they are written", async () => {
      const fetchMock = serve();
      renderWithRouter(ROUTES, { entries: ["/tables?owner=payments"] });
      await screen.findByText("invoices");
      await waitFor(() => expect(last(fetchMock).getAll("owner")).toEqual(["payments"]));
      expect(screen.queryByRole("note")).not.toBeInTheDocument();
      const unowned = serve();
      renderWithRouter(ROUTES, { entries: ["/tables?unowned=true"] });
      await waitFor(() => expect(last(unowned).get("unowned")).toBe("true"));
    });

    test("the columns' list sets a table type back, the tables' list a data type", async () => {
      const columns = serve();
      renderWithRouter(ROUTES, { entries: ["/columns?tableType=VIEW"] });
      await screen.findByText("invoices");
      expect(await screen.findByRole("note")).toBeInTheDocument();
      expect(last(columns).has("tableType")).toBe(false);
    });

    test("the waiting-suggestions filter is in the address of the lists (hasWaitingSuggestions)", async () => {
      const fetchMock = serve();
      renderWithRouter(ROUTES, { entries: ["/columns?hasWaitingSuggestions=true"] });
      await screen.findByText("invoices");
      expect(last(fetchMock).get("hasWaitingSuggestions")).toBe("true");
      expect(screen.getByRole("button", { name: /Filters/ })).toHaveTextContent("1");
    });
  });

  describe("Copy link", () => {
    test("copies the absolute address of what is applied, and says so where a screen reader hears it", async () => {
      const user = userEvent.setup();
      const write = vi.fn(async () => undefined);
      clipboard(write);
      serve();
      renderWithRouter(ROUTES, { entries: ["/tables?databaseId=1&origin=API_IMPORT"] });
      await screen.findByText("invoices");
      await user.click(screen.getByRole("button", { name: "Copy link" }));
      expect(write).toHaveBeenCalledWith(`${window.location.origin}/tables?databaseId=1&origin=API_IMPORT&sort=path`);
      expect((await screen.findByText("Link copied")).closest("[aria-live]")).toHaveAttribute("aria-live", "polite");
    });

    test("an unfiltered view is copied with the marker, so that it opens unfiltered for somebody who remembers filters", async () => {
      const user = userEvent.setup();
      const write = vi.fn(async () => undefined);
      clipboard(write);
      serve();
      renderWithRouter(ROUTES, { entries: ["/tables"] });
      await screen.findByText("invoices");
      await user.click(screen.getByRole("button", { name: "Copy link" }));
      expect(write).toHaveBeenCalledWith(`${window.location.origin}/tables?sort=path&filters=none`);
    });

    test("a text that is still being typed is not in the copied link", async () => {
      const user = userEvent.setup();
      const write = vi.fn(async () => undefined);
      clipboard(write);
      serve();
      renderWithRouter(ROUTES, { entries: ["/tables?databaseId=1"] });
      await screen.findByText("invoices");
      await user.click(screen.getByRole("button", { name: /Filters/ }));
      await user.type(screen.getByRole("textbox", { name: "Name or description" }), "half");
      await user.click(screen.getByRole("button", { name: "Copy link" }));
      expect(write).toHaveBeenCalledWith(`${window.location.origin}/tables?databaseId=1&sort=path`);
    });

    test("a clipboard that refuses, or is not there, offers the address to copy by hand", async () => {
      const user = userEvent.setup();
      clipboard(vi.fn(async () => Promise.reject(new Error("denied"))));
      serve();
      const first = renderWithRouter(ROUTES, { entries: ["/tables?databaseId=1"] });
      await screen.findByText("invoices");
      await user.click(screen.getByRole("button", { name: "Copy link" }));
      const field = await screen.findByRole("textbox", { name: "Link to this view" });
      expect(field).toHaveValue(`${window.location.origin}/tables?databaseId=1&sort=path`);
      expect(field).toHaveAttribute("readonly");
      expect(field).toHaveFocus();
      expect(screen.queryByText("Link copied")).not.toBeInTheDocument();
      first.unmount();

      // Plain http on a host that is not localhost has no clipboard at all.
      Object.defineProperty(navigator, "clipboard", { configurable: true, value: undefined });
      renderWithRouter(ROUTES, { entries: ["/tables"] });
      await screen.findByText("invoices");
      await user.click(screen.getByRole("button", { name: "Copy link" }));
      expect(await screen.findByRole("textbox", { name: "Link to this view" })).toHaveValue(`${window.location.origin}/tables?sort=path&filters=none`);
    });
  });

  describe("Explorer, Duplicates and Graph", () => {
    test("the explorer's search is in the address, after the debounce, and a link brings it", async () => {
      const user = userEvent.setup();
      const fetchMock = serve([{ match: /\/api\/v1\/assets\?.*q=cust/, respond: () => jsonResponse(200, page([asset({ id: 12, name: "customers" })])) }]);
      const { router } = renderWithRouter(ROUTES, { entries: ["/explorer"] });
      await user.type(await screen.findByRole("textbox", { name: "Search the catalog" }), "cust");
      await waitFor(() => expect(router.state.location.search).toBe("?q=cust"));
      await waitFor(() => expect(calls(fetchMock, "/api/v1/assets").some((query) => query.get("q") === "cust")).toBe(true));
    });

    test("the duplicates' filters are in the address, and a database that is gone is left out with the note", async () => {
      remember("duplicates.filter.q", "mine");
      const fetchMock = serve();
      const { router } = renderWithRouter(ROUTES, { entries: ["/duplicates?q=email&databaseId=99"] });
      await screen.findByRole("heading", { level: 2, name: "Duplicates" });
      expect(await screen.findByRole("note")).toBeInTheDocument();
      await waitFor(() => expect(router.state.location.search).toBe("?q=email"));
      await waitFor(() => expect(calls(fetchMock, "/api/v1/duplicate-candidates").at(-1)?.has("databaseId")).toBe(false));
      expect(calls(fetchMock, "/api/v1/duplicate-candidates").at(-1)?.get("q")).toBe("email");
      expect(stored("duplicates.filter.q")).toBe('"mine"');
    });

    test("a database that the catalog got since its list was cached is kept in the duplicates' address", async () => {
      const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
      queryClient.setQueryData(["databases", "options"], { ...page([database()]), total: 1 }, { updatedAt: Date.now() - 60_000 });
      const fetchMock = serve([{ match: "/api/v1/databases", respond: () => jsonResponse(200, page([database(), database({ id: 2, name: "shipping" })])) }]);
      const { router } = renderWithRouter(ROUTES, { entries: ["/duplicates?databaseId=2"], queryClient });
      await screen.findByRole("heading", { level: 2, name: "Duplicates" });
      await new Promise((resolve) => setTimeout(resolve, 100));
      expect(screen.queryByRole("note")).not.toBeInTheDocument();
      expect(router.state.location.search).toBe("?databaseId=2");
      expect(calls(fetchMock, "/api/v1/duplicate-candidates").at(-1)?.get("databaseId")).toBe("2");
    });

    test("the lineage screen's address says its database and its steps, and what is remembered is not overwritten by a link", async () => {
      remember("lineage.filter.databaseId", 1);
      remember("lineage.upstream", 5);
      const write = vi.fn(async () => undefined);
      const user = userEvent.setup();
      clipboard(write);
      const fetchMock = serve();
      const { router } = renderWithRouter(ROUTES, { entries: ["/lineage?focusId=3&downstream=0&columnId=33"] });
      await screen.findByRole("heading", { level: 2, name: "Lineage" });
      // The focus and the column are not filters: the person's own database stays, and so does the number of steps the link is silent about.
      await waitFor(() => expect(calls(fetchMock, "/api/v1/lineage").at(-1)?.get("upstream")).toBe("5"));
      expect(calls(fetchMock, "/api/v1/lineage").at(-1)?.get("downstream")).toBe("0");
      expect(calls(fetchMock, "/api/v1/lineage").at(-1)?.has("databaseId")).toBe(false);
      await waitFor(() => expect(router.state.location.search).toBe("?databaseId=1&focusId=3&columnId=33&upstream=5&downstream=0"));
      await user.click(screen.getByRole("button", { name: "Copy link" }));
      expect(write).toHaveBeenCalledWith(`${window.location.origin}/lineage?databaseId=1&focusId=3&columnId=33&upstream=5&downstream=0&colorBy=none`);
      // A link that names a database shows it and leaves the remembered one alone.
      await act(() => router.navigate("/lineage?databaseId=2"));
      expect(stored("lineage.filter.databaseId")).toBe("1");
      expect(stored("lineage.upstream")).toBe("5");
    });

    test("a copied lineage link says the steps, both lists of opened tables, which are remembered nowhere, and the colouring", async () => {
      const write = vi.fn(async () => undefined);
      const user = userEvent.setup();
      clipboard(write);
      const fetchMock = serve();
      const { router } = renderWithRouter(ROUTES, { entries: ["/lineage?focusId=3&upstreamOfId=1&downstreamOfId=4&downstreamOfId=3"] });
      await screen.findByRole("heading", { level: 2, name: "Lineage" });
      await waitFor(() => expect(calls(fetchMock, "/api/v1/lineage").at(-1)?.getAll("downstreamOfId")).toEqual(["4", "3"]));
      expect(calls(fetchMock, "/api/v1/lineage").at(-1)?.getAll("upstreamOfId")).toEqual(["1"]);
      // The live address says neither number of steps; the copied link says both.
      expect(router.state.location.search).toBe("?focusId=3&upstreamOfId=1&downstreamOfId=4&downstreamOfId=3");
      await user.click(screen.getByRole("button", { name: "Copy link" }));
      expect(write).toHaveBeenCalledWith(
        `${window.location.origin}/lineage?focusId=3&upstream=3&downstream=3&upstreamOfId=1&downstreamOfId=4&downstreamOfId=3&colorBy=none&filters=none`,
      );
      expect(Object.keys(localStorage).filter((key) => key.startsWith(`${KEY}.lineage.`) && !key.endsWith(".filtersOpen"))).toEqual([]);
    });

    test("a filter changed on a link that says how far the picture goes leaves the remembered steps, changing them does not", async () => {
      remember("lineage.upstream", 5);
      const user = userEvent.setup();
      const fetchMock = serve();
      const { router } = renderWithRouter(ROUTES, { entries: ["/lineage?focusId=3&upstream=0&downstream=2&filters=none"] });
      await waitFor(() => expect(calls(fetchMock, "/api/v1/lineage").at(-1)?.get("upstream")).toBe("0"));
      await user.click(screen.getByRole("button", { name: /Filters/ }));
      await user.click(screen.getByRole("combobox", { name: "Database" }));
      await user.click(await screen.findByRole("option", { name: database().name }));
      // The filter takes over as ever; how far the link goes is the link's, not the person's.
      await waitFor(() => expect(stored("lineage.filter.databaseId")).toBe("1"));
      expect(stored("lineage.upstream")).toBe("5");
      expect(stored("lineage.downstream")).toBeNull();
      expect(router.state.location.search).toBe("?databaseId=1&focusId=3&upstream=0&downstream=2");
      await user.click(screen.getByRole("button", { name: "One step fewer towards the results" }));
      await waitFor(() => expect(stored("lineage.downstream")).toBe("1"));
      expect(stored("lineage.upstream")).toBe("5");
    });

    test("a colouring chosen in the select is remembered and never sent to the server", async () => {
      const user = userEvent.setup();
      const fetchMock = serve();
      const { router } = renderWithRouter(ROUTES, { entries: ["/lineage"] });
      await screen.findByRole("heading", { level: 2, name: "Lineage" });
      await user.click(screen.getByRole("combobox", { name: "Colouring" }));
      await user.click(await screen.findByRole("option", { name: "Owner" }));
      await waitFor(() => expect(router.state.location.search).toBe("?colorBy=owner"));
      expect(stored("lineage.colorBy")).toBe('"owner"');
      expect(stored("lineage.colorClassification")).toBe("null");
      expect(calls(fetchMock, "/api/v1/lineage").every((params) => !params.has("colorBy") && !params.has("colorClassification"))).toBe(true);
    });

    test("the lineage screen opened with no colouring in its address shows the remembered one and then says it", async () => {
      remember("lineage.colorBy", "classification");
      remember("lineage.colorClassification", "gdpr");
      const fetchMock = serve();
      const { router } = renderWithRouter(ROUTES, { entries: ["/lineage"] });
      await screen.findByRole("heading", { level: 2, name: "Lineage" });
      await waitFor(() => expect(router.state.location.search).toBe("?colorBy=classification&colorClassification=gdpr"));
      await waitFor(() => expect(calls(fetchMock, "/api/v1/lineage").length).toBeGreaterThan(0));
      expect(calls(fetchMock, "/api/v1/lineage").every((params) => !params.has("colorBy") && !params.has("colorClassification"))).toBe(true);
      expect(screen.queryByRole("note")).not.toBeInTheDocument();
    });

    test("a link with another colouring shows it and leaves the remembered one alone, also after a filter change there", async () => {
      remember("lineage.colorBy", "classification");
      remember("lineage.colorClassification", "gdpr");
      const user = userEvent.setup();
      serve();
      const { router } = renderWithRouter(ROUTES, { entries: ["/lineage?colorBy=transformation&filters=none"] });
      await screen.findByRole("heading", { level: 2, name: "Lineage" });
      expect(screen.getByRole("combobox", { name: "Colouring" })).toHaveValue("What happens to the data");
      await user.click(screen.getByRole("button", { name: /Filters/ }));
      await user.click(screen.getByRole("combobox", { name: "Database" }));
      await user.click(await screen.findByRole("option", { name: database().name }));
      await waitFor(() => expect(stored("lineage.filter.databaseId")).toBe("1"));
      expect(stored("lineage.colorBy")).toBe('"classification"');
      expect(stored("lineage.colorClassification")).toBe('"gdpr"');
      await waitFor(() => expect(router.state.location.search).toBe("?databaseId=1&colorBy=transformation"));
      expect(screen.getByRole("combobox", { name: "Colouring" })).toHaveValue("What happens to the data");
    });

    test("a copied link of an uncoloured lineage picture stays uncoloured for somebody who remembers a colouring", async () => {
      remember("lineage.colorBy", "owner");
      const fetchMock = serve();
      const { router } = renderWithRouter(ROUTES, { entries: ["/lineage?colorBy=none&filters=none"] });
      await screen.findByRole("heading", { level: 2, name: "Lineage" });
      await waitFor(() => expect(calls(fetchMock, "/api/v1/lineage").length).toBeGreaterThan(0));
      expect(screen.getByRole("combobox", { name: "Colouring" })).toHaveValue("No colouring");
      expect(router.state.location.search).toBe("?colorBy=none");
      expect(stored("lineage.colorBy")).toBe('"owner"');
    });

    test("a link that says another colouring does not get the remembered classification, and one that says a key with it drops it", async () => {
      remember("lineage.colorBy", "classification");
      remember("lineage.colorClassification", "gdpr");
      serve();
      const { router } = renderWithRouter(ROUTES, { entries: ["/lineage?colorBy=owner"] });
      await screen.findByRole("heading", { level: 2, name: "Lineage" });
      expect(router.state.location.search).toBe("?colorBy=owner");
      expect(screen.queryByRole("note")).not.toBeInTheDocument();
      await act(() => router.navigate("/lineage?colorBy=owner&colorClassification=gdpr"));
      await waitFor(() => expect(router.state.location.search).toBe("?colorBy=owner"));
      expect(screen.getByRole("note")).toHaveTextContent("Part of the link you opened no longer applies");
      expect(stored("lineage.colorBy")).toBe('"classification"');
      expect(stored("lineage.colorClassification")).toBe('"gdpr"');
    });

    test("the view, the level and the ends of the lineage screen's list of paths are remembered nowhere", async () => {
      const user = userEvent.setup();
      serve();
      const { router } = renderWithRouter(ROUTES, { entries: ["/lineage"] });
      await screen.findByRole("heading", { level: 2, name: "Lineage" });
      await user.click(screen.getByRole("radio", { name: "Paths" }));
      await user.click(await screen.findByRole("radio", { name: "Columns" }));
      await waitFor(() => expect(router.state.location.search).toBe("?view=paths&level=COLUMN"));
      await user.click(screen.getByRole("combobox", { name: "To" }));
      await user.click(await screen.findByRole("option", { name: invoices.path }));
      await waitFor(() => expect(router.state.location.search).toBe("?view=paths&level=COLUMN&toId=10"));
      expect(Object.keys(localStorage).filter((key) => key.startsWith(`${KEY}.lineage.`) && !key.endsWith(".filtersOpen"))).toEqual([]);
    });

    test("the graph keeps its focus and its query in the address beside the filters, and an old link still opens", async () => {
      remember("graph.filter.databaseId", 1);
      const fetchMock = serve();
      renderWithRouter(ROUTES, { entries: ["/graph?query=MATCH%20(t)%20RETURN%20t"] });
      await screen.findByRole("heading", { level: 2, name: "Graph" });
      // A link with only a query (no filter) is the query on top of what the person remembers: it always was.
      await waitFor(() => expect(calls(fetchMock, "/api/v1/graph").at(-1)?.get("query")).toBe("MATCH (t) RETURN t"));
      expect(calls(fetchMock, "/api/v1/graph").at(-1)?.get("databaseId")).toBe("1");
    });

    test("the graph's address with a filter shows exactly those, and the waiting-suggestions filter never reaches the graph", async () => {
      remember("graph.filter.databaseId", 1);
      remember("graph.filter.waitingSuggestions", "yes");
      const fetchMock = serve();
      renderWithRouter(ROUTES, { entries: ["/graph?origin=API_IMPORT&hasWaitingSuggestions=true&level=SCHEMA&depth=3&linkKind=REFERENCES&linkedOnly=true"] });
      await screen.findByRole("heading", { level: 2, name: "Graph" });
      await waitFor(() => expect(calls(fetchMock, "/api/v1/graph").length).toBeGreaterThan(0));
      for (const query of calls(fetchMock, "/api/v1/graph")) {
        expect(query.has("hasWaitingSuggestions")).toBe(false);
        expect(query.has("databaseId")).toBe(false);
      }
      const query = calls(fetchMock, "/api/v1/graph").at(-1)!;
      expect(query.get("origin")).toBe("API_IMPORT");
      expect(query.get("level")).toBe("SCHEMA");
      expect(query.getAll("linkKind")).toEqual(["REFERENCES"]);
      expect(query.get("linkedOnly")).toBe("true");
    });

    test("a link with filters and no level or depth shows the remembered ones, and the copied link says them", async () => {
      remember("graph.level", "SCHEMA");
      remember("graph.depth", 3);
      const write = vi.fn(async () => undefined);
      const user = userEvent.setup();
      clipboard(write);
      const fetchMock = serve();
      const { router } = renderWithRouter(ROUTES, { entries: ["/graph?origin=API_IMPORT"] });
      await screen.findByRole("heading", { level: 2, name: "Graph" });
      await waitFor(() => expect(calls(fetchMock, "/api/v1/graph").at(-1)?.get("level")).toBe("SCHEMA"));
      expect(calls(fetchMock, "/api/v1/graph").at(-1)?.get("origin")).toBe("API_IMPORT");
      await waitFor(() => expect(router.state.location.search).toBe("?origin=API_IMPORT&level=SCHEMA&depth=3"));
      expect(stored("graph.level")).toBe('"SCHEMA"');
      expect(stored("graph.depth")).toBe("3");
      // Even at the default, a copied link says the level, the depth and whether suggested links are shown.
      await user.click(screen.getByRole("button", { name: "Copy link" }));
      expect(write).toHaveBeenCalledWith(`${window.location.origin}/graph?origin=API_IMPORT&level=SCHEMA&depth=3&suggestedLinks=false`);
    });

    test.each([
      ["linkKind=REFERENCES", ["REFERENCES"], null],
      ["linkedOnly=true", [], "true"],
    ])("a graph link with only %s is a filtered link: what is remembered is neither used nor overwritten", async (search, kinds, linkedOnly) => {
      remember("graph.filter.databaseId", 1);
      remember("graph.linkKinds", ["DUPLICATES"]);
      const fetchMock = serve();
      const { router } = renderWithRouter(ROUTES, { entries: [`/graph?${search}`] });
      await screen.findByRole("heading", { level: 2, name: "Graph" });
      await waitFor(() => expect(calls(fetchMock, "/api/v1/graph").length).toBeGreaterThan(0));
      const query = calls(fetchMock, "/api/v1/graph").at(-1)!;
      expect(query.has("databaseId")).toBe(false);
      expect(query.getAll("linkKind")).toEqual(kinds);
      expect(query.get("linkedOnly")).toBe(linkedOnly);
      expect(router.state.location.search).toBe(`?${search}`);
      expect(stored("graph.filter.databaseId")).toBe("1");
      expect(stored("graph.linkKinds")).toBe('["DUPLICATES"]');
    });

    test("a focus from the address leaves the filters alone, and clearing it goes through the address too", async () => {
      const user = userEvent.setup();
      serve();
      const { router } = renderWithRouter(ROUTES, { entries: ["/graph?focusId=10&depth=2"] });
      await screen.findByRole("heading", { level: 2, name: "Graph" });
      await user.click(await screen.findByRole("button", { name: "Clear focus" }));
      await waitFor(() => expect(router.state.location.search).not.toContain("focusId"));
      expect(within(document.body).queryByText(/Focus/)).not.toBeInTheDocument();
    });
  });
});
