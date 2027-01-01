import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { act, renderWithRouter, screen, waitFor } from "../test/render";
import Columns from "./Columns";
import Graph from "./Graph";
import Tables from "./Tables";
import { asset, page, toadieSettings } from "../test/assetFixtures";
import { classification, database } from "../test/databaseFixtures";
import { assetDetail, graph } from "../test/graphFixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { EXPLORER_FIELDS, GRAPH_FIELDS, LIST_FIELDS } from "../utils/filterFields";
import { buildSearch, paramsOf, readAddress, resolveValues, type Values } from "../utils/viewAddress";

vi.mock("@xyflow/react", () => import("../test/reactFlowStub"));

// The filter by what is said about Toadie: one field of the shared set, a select in the panel that is there where Toadie is, and
// always where the filter is in force.

const KEY = "hypatia.viewSettings";
const remember = (name: string, value: unknown) => localStorage.setItem(`${KEY}.${name}`, JSON.stringify(value));
const stored = (name: string) => localStorage.getItem(`${KEY}.${name}`);

function serve(browserUrl: string | null | "loading", extra: MockRoute[] = []) {
  const settings: MockRoute =
    browserUrl === "loading"
      ? { match: "/api/v1/toadie", respond: () => new Promise<Response>(() => undefined) }
      : { match: "/api/v1/toadie", respond: { status: 200, body: toadieSettings(browserUrl) } };
  const fetchMock = mockFetch([
    ...extra,
    settings,
    { match: /\/api\/v1\/assets\?.*kind=SCHEMA/, respond: () => jsonResponse(200, page([asset({ id: 5, kind: "SCHEMA", name: "public" })])) },
    { match: "/api/v1/assets", respond: () => jsonResponse(200, page([asset({ id: 10, name: "invoices" })])) },
    { match: "/api/v1/assets/10", respond: { status: 200, body: assetDetail({ id: 10, kind: "TABLE", name: "invoices" }) } },
    { match: "/api/v1/databases", respond: () => jsonResponse(200, page([database()])) },
    { match: "/api/v1/classifications", respond: { status: 200, body: { items: [classification()] } } },
    { match: "/api/v1/owners", respond: { status: 200, body: { items: [] } } },
    { match: "/api/v1/suggestions/counts", respond: { status: 200, body: { items: [] } } },
    { match: "/api/v1/graph/positions", respond: { status: 200, body: { level: "TABLE", positions: [] } } },
    { match: "/api/v1/graph", respond: () => jsonResponse(200, graph()) },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}
const asked = (fetchMock: ReturnType<typeof serve>, path: string) =>
  fetchMock.mock.calls
    .map(([url]) => new URL(String(url), "http://x"))
    .filter((url) => url.pathname === path && url.searchParams.get("kind") !== "SCHEMA")
    .map((url) => url.searchParams);
const last = (fetchMock: ReturnType<typeof serve>, path = "/api/v1/assets") => asked(fetchMock, path).at(-1)!;

const ROUTES = [
  { path: "/tables", element: <Tables /> },
  { path: "/columns", element: <Columns /> },
  { path: "/graph", element: <Graph /> },
];

describe("the Toadie filter, as a field", () => {
  test("it is in the set of the lists and of the graph, and not in the explorer's", () => {
    expect(LIST_FIELDS).toHaveProperty("toadieReference");
    expect(GRAPH_FIELDS).toHaveProperty("toadieReference");
    expect(EXPLORER_FIELDS).not.toHaveProperty("toadieReference");
  });

  test.each(["ANY", "SAME", "USED_BY", "NONE"] as const)("%s is read from the address, written back, and asked of the API as it is", (word) => {
    const read = readAddress(LIST_FIELDS, `?toadieReference=${word}`);
    expect(read.invalid).toEqual([]);
    expect(read.values.toadieReference).toBe(word);
    const initials = Object.fromEntries(Object.entries(LIST_FIELDS).map(([key, field]) => [key, field.initial])) as Values<typeof LIST_FIELDS>;
    const values = { ...resolveValues(LIST_FIELDS, readAddress(LIST_FIELDS, "?filters=none"), initials), toadieReference: word };
    expect(buildSearch(new URLSearchParams(), LIST_FIELDS, values, false)).toBe(`?toadieReference=${word}`);
    expect(paramsOf(LIST_FIELDS, values, "asset")).toMatchObject({ toadieReference: word });
  });

  test.each(["any", "SOMETHING", "", "SAME,USED_BY"])("%j is not a value", (word) => {
    expect(readAddress(LIST_FIELDS, `?toadieReference=${word}`).invalid).toEqual(["toadieReference"]);
  });

  test("twice is not a value", () => {
    expect(readAddress(LIST_FIELDS, "?toadieReference=SAME&toadieReference=NONE").invalid).toEqual(["toadieReference"]);
  });
});

describe("the Toadie filter, in the panel", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  async function open(user: ReturnType<typeof userEvent.setup>) {
    await screen.findByText("invoices");
    await user.click(screen.getByRole("button", { name: /Filters/ }));
  }

  test("where Toadie has an address the list offers it, with what its options say and the hint, and the choice is sent", async () => {
    const user = userEvent.setup();
    const fetchMock = serve("https://toadie.example.test");
    const { router } = renderWithRouter(ROUTES, { entries: ["/tables"] });
    await open(user);
    const select = await screen.findByRole("combobox", { name: "Linked to Toadie" });
    expect(select).toHaveAccessibleDescription("A link on a database or schema counts for what is below it.");
    // The hint is not drawn beside the control (it would make it wider and taller than the others): it shows as a tooltip on focus.
    await act(async () => select.focus());
    expect(await screen.findByRole("tooltip")).toHaveTextContent("A link on a database or schema counts for what is below it.");
    await user.click(select);
    expect((await screen.findAllByRole("option")).map((option) => option.textContent)).toEqual([
      "Any link",
      "Same as something",
      "Used by something",
      "Not linked",
    ]);
    await user.click(screen.getByRole("option", { name: "Used by something" }));
    await waitFor(() => expect(last(fetchMock).get("toadieReference")).toBe("USED_BY"));
    expect(router.state.location.search).toContain("toadieReference=USED_BY");
    expect(stored("tables.filter.toadieReference")).toBe('"USED_BY"');
    expect(screen.getByRole("button", { name: /Filters/ })).toHaveTextContent("1");
    // Clear filters takes it away again, from the request and from memory.
    await user.click(screen.getByRole("button", { name: "Clear filters" }));
    await waitFor(() => expect(last(fetchMock).has("toadieReference")).toBe(false));
    expect(stored("tables.filter.toadieReference")).toBe("null");
  });

  test("the list of columns has it too, under its own key", async () => {
    const user = userEvent.setup();
    const fetchMock = serve("https://toadie.example.test");
    renderWithRouter(ROUTES, { entries: ["/columns"] });
    await open(user);
    await user.click(await screen.findByRole("combobox", { name: "Linked to Toadie" }));
    await user.click(await screen.findByRole("option", { name: "Not linked" }));
    await waitFor(() => expect(last(fetchMock).get("toadieReference")).toBe("NONE"));
    expect(stored("columns.filter.toadieReference")).toBe('"NONE"');
    expect(stored("tables.filter.toadieReference")).toBeNull();
  });

  test("where Toadie has no address and nothing is in force, there is no such control", async () => {
    const user = userEvent.setup();
    serve(null);
    renderWithRouter(ROUTES, { entries: ["/tables"] });
    await open(user);
    await screen.findByRole("combobox", { name: "Origin" });
    expect(screen.queryByRole("combobox", { name: "Linked to Toadie" })).not.toBeInTheDocument();
  });

  test("while that is not known yet, there is none either, and nothing flickers into the request", async () => {
    const user = userEvent.setup();
    const fetchMock = serve("loading");
    renderWithRouter(ROUTES, { entries: ["/tables"] });
    await open(user);
    await screen.findByRole("combobox", { name: "Origin" });
    expect(screen.queryByRole("combobox", { name: "Linked to Toadie" })).not.toBeInTheDocument();
    expect(last(fetchMock).has("toadieReference")).toBe(false);
  });

  test("a filter that an address brings is shown, so it can be seen and cleared, also where Toadie has no address", async () => {
    const user = userEvent.setup();
    const fetchMock = serve(null);
    renderWithRouter(ROUTES, { entries: ["/tables?toadieReference=SAME"] });
    await open(user);
    const select = await screen.findByRole("combobox", { name: "Linked to Toadie" });
    expect(select).toHaveValue("Same as something");
    expect(last(fetchMock).get("toadieReference")).toBe("SAME");
    await user.click(screen.getByRole("button", { name: "Clear filters" }));
    await waitFor(() => expect(last(fetchMock).has("toadieReference")).toBe(false));
    // Nothing in force any more, and none is offered.
    await waitFor(() => expect(screen.queryByRole("combobox", { name: "Linked to Toadie" })).not.toBeInTheDocument());
  });

  test("so is one that is remembered, while the setting is still being read, with its value kept", async () => {
    const user = userEvent.setup();
    const fetchMock = serve("loading");
    remember("tables.filter.toadieReference", "USED_BY");
    renderWithRouter(ROUTES, { entries: ["/tables"] });
    await open(user);
    expect(await screen.findByRole("combobox", { name: "Linked to Toadie" })).toHaveValue("Used by something");
    expect(last(fetchMock).get("toadieReference")).toBe("USED_BY");
    expect(stored("tables.filter.toadieReference")).toBe('"USED_BY"');
  });

  test("a word that is not one is left out of the link, with the note, and never sent", async () => {
    const fetchMock = serve("https://toadie.example.test");
    renderWithRouter(ROUTES, { entries: ["/tables?toadieReference=SOMETHING"] });
    expect(await screen.findByRole("note")).toBeInTheDocument();
    await screen.findByText("invoices");
    for (const query of asked(fetchMock, "/api/v1/assets")) expect(query.has("toadieReference")).toBe(false);
  });

  test("the graph asks with it, and a focus leaves it out like the other filters", async () => {
    const fetchMock = serve("https://toadie.example.test");
    const first = renderWithRouter(ROUTES, { entries: ["/graph?toadieReference=NONE"] });
    await screen.findByRole("heading", { level: 2, name: "Graph" });
    await waitFor(() => expect(last(fetchMock, "/api/v1/graph").get("toadieReference")).toBe("NONE"));
    expect(stored("graph.filter.toadieReference")).toBeNull();
    first.unmount();
    const other = serve("https://toadie.example.test");
    renderWithRouter(ROUTES, { entries: ["/graph?toadieReference=NONE&focusId=10"] });
    await screen.findByRole("heading", { level: 2, name: "Graph" });
    await waitFor(() => expect(asked(other, "/api/v1/graph").length).toBeGreaterThan(0));
    expect(last(other, "/api/v1/graph").has("toadieReference")).toBe(false);
  });

  test("the graph's panel has the control, and a choice there is remembered under the graph's key", async () => {
    const user = userEvent.setup();
    const fetchMock = serve("https://toadie.example.test");
    renderWithRouter(ROUTES, { entries: ["/graph"] });
    await screen.findByRole("heading", { level: 2, name: "Graph" });
    await user.click(screen.getByRole("button", { name: /Filters/ }));
    await user.click(await screen.findByRole("combobox", { name: "Linked to Toadie" }));
    await user.click(await screen.findByRole("option", { name: "Same as something" }));
    await waitFor(() => expect(last(fetchMock, "/api/v1/graph").get("toadieReference")).toBe("SAME"));
    expect(stored("graph.filter.toadieReference")).toBe('"SAME"');
  });
});
