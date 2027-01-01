import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { QueryClient } from "@tanstack/react-query";
import { screen, waitFor, within } from "@testing-library/react";
import { useLocation } from "react-router-dom";
import Graph from "./Graph";
import type { SuggestedGraphLine } from "../api/graph";
import { page } from "../test/assetFixtures";
import { classification } from "../test/databaseFixtures";
import { assetDetail, graph, graphEdge, graphNode } from "../test/graphFixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { renderWithProviders } from "../test/render";
import { fitBoundsCalls } from "../test/reactFlowStub";

// React Flow needs DOM measurement happy-dom cannot give: the shared stub draws the real node faces as a list.
vi.mock("@xyflow/react", () => import("../test/reactFlowStub"));
vi.mock("../components/QueryEditor", () => ({
  default: ({ value, ariaLabel }: { value: string; ariaLabel: string }) => <textarea aria-label={ariaLabel} defaultValue={value} />,
}));

// The switch "Show suggested links": off at first and remembered, its lines drawn over the graph that is there (never part of its
// layout), a quiet note when they cannot be had, and a click on a line leads to the suggestions behind it.

const KEY = "hypatia.viewSettings.graph.suggestedLinks";
const ADD: SuggestedGraphLine = { sourceId: 10, targetId: 11, kind: "REFERENCES", action: "ADD", count: 3 };
const REMOVE: SuggestedGraphLine = { sourceId: 10, targetId: 11, kind: "REFERENCES", action: "REMOVE", count: 1 };
const LINEAGE: SuggestedGraphLine = { sourceId: 11, targetId: 10, kind: "DERIVED_FROM", action: "ADD", count: 2 };

function Location() {
  const location = useLocation();
  return <output data-testid="location">{location.pathname + location.search}</output>;
}

function setup(lines: SuggestedGraphLine[], extra: MockRoute[] = []) {
  const fetchMock = mockFetch([
    ...extra,
    { method: "POST", match: "/api/v1/graph/suggested-links", respond: () => jsonResponse(200, { level: "TABLE", lines, truncated: false }) },
    { match: "/api/v1/graph/positions", respond: { status: 200, body: { level: "TABLE", positions: [] } } },
    { match: "/api/v1/graph", respond: () => jsonResponse(200, graph()) },
    { match: "/api/v1/saved-filters", respond: () => jsonResponse(200, page([])) },
    { match: "/api/v1/assets/10", respond: { status: 200, body: assetDetail({ id: 10, kind: "TABLE", name: "invoices" }) } },
    { match: "/api/v1/query/vocabulary", respond: { status: 200, body: { labels: [], relationships: [], examples: [] } } },
    { match: "/api/v1/query/check", method: "POST", respond: { status: 200, body: { valid: true, diagnostics: [] } } },
    { match: "/api/v1/databases", respond: { status: 200, body: page([]) } },
    { match: "/api/v1/classifications", respond: { status: 200, body: { items: [classification()] } } },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}

const overlayCalls = (fetchMock: ReturnType<typeof setup>) =>
  fetchMock.mock.calls.filter(([url, init]) => url === "/api/v1/graph/suggested-links" && init?.method === "POST");
const graphCalls = (fetchMock: ReturnType<typeof setup>) =>
  fetchMock.mock.calls.map(([url]) => String(url)).filter((url) => url.startsWith("/api/v1/graph?"));

const renderGraph = (route = "/graph", queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })) =>
  renderWithProviders(
    <>
      <Graph />
      <Location />
    </>,
    { route, queryClient },
  );
const location = () => screen.getByTestId("location").textContent;
const toggle = () => screen.getByRole("switch", { name: "Show suggested links" });

describe("suggested links on the graph", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
    fitBoundsCalls.length = 0;
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("off at first: nothing is asked, nothing is drawn, the legend knows only the confirmed lines", async () => {
    const fetchMock = setup([ADD]);
    renderGraph();
    await screen.findByTestId("node:10");
    expect(toggle()).not.toBeChecked();
    expect(overlayCalls(fetchMock)).toHaveLength(0);
    expect(screen.queryByTestId(/^suggested:/)).not.toBeInTheDocument();
    expect(screen.queryByText("Suggested addition")).not.toBeInTheDocument();
    expect(screen.queryByRole("region", { name: "Suggested links" })).not.toBeInTheDocument();
  });

  test("on: the lines between the nodes on screen are asked for with their level and ids, and drawn apart from the confirmed ones", async () => {
    const user = userEvent.setup();
    const fetchMock = setup([ADD, REMOVE]);
    renderGraph();
    await screen.findByTestId("node:10");
    await user.click(toggle());
    const added = await screen.findByTestId("suggested:REFERENCES:ADD:10:11");
    // An addition says "+" and how many; a removal says "−" and how many, and lies under the line it would take away.
    expect(added).toHaveTextContent("+3");
    expect(added).toHaveAttribute("data-arrow", "true");
    expect(added).toHaveAttribute("data-dash", "10 3 2 3");
    expect(screen.getByTestId("suggested:REFERENCES:REMOVE:10:11")).toHaveTextContent("\u22121");
    // The confirmed line is still the confirmed line, and the same one.
    expect(screen.getByTestId("edge:10>11")).toHaveAttribute("data-dash", "");
    const asked = overlayCalls(fetchMock);
    expect(asked).toHaveLength(1);
    expect(JSON.parse(String(asked[0][1]?.body))).toEqual({ level: "TABLE", nodeIds: [10, 11] });
    // The legend tells what the new lines mean, only now.
    expect(screen.getByText("+ Suggested addition")).toBeInTheDocument();
    expect(screen.getByText("\u2212 Suggested removal")).toBeInTheDocument();
  });

  test("showing them changes nothing about the graph: the same request, the same nodes, no new layout, the filters as they were", async () => {
    const user = userEvent.setup();
    const fetchMock = setup([ADD]);
    renderGraph("/graph?level=TABLE&linkedOnly=true");
    await screen.findByTestId("node:10");
    await waitFor(() => expect(fitBoundsCalls.length).toBeGreaterThan(0));
    const before = { graphCalls: graphCalls(fetchMock), fits: fitBoundsCalls.length, nodes: screen.getAllByTestId(/^node:/).length };
    await user.click(toggle());
    await screen.findByTestId("suggested:REFERENCES:ADD:10:11");
    expect(graphCalls(fetchMock)).toEqual(before.graphCalls);
    expect(fitBoundsCalls).toHaveLength(before.fits);
    expect(screen.getAllByTestId(/^node:/)).toHaveLength(before.nodes);
    expect(location()).toContain("linkedOnly=true");
    // A view setting, not a filter: it is not one of the filters the page counts, and it is not a parameter of the graph.
    expect(new URL(graphCalls(fetchMock).at(-1) ?? "", "http://x").searchParams.has("suggestedLinks")).toBe(false);
    expect(screen.queryByText(/^Filters \(\d/)).not.toBeInTheDocument();
  });

  test("hiding a kind hides what was suggested of it, on the canvas and in the list, and asks the same as before", async () => {
    const user = userEvent.setup();
    const fetchMock = setup([ADD, REMOVE]);
    renderGraph("/graph?suggestedLinks=true");
    await screen.findByTestId("suggested:REFERENCES:ADD:10:11");
    const list = () => screen.queryAllByRole("link", { name: /: Reference, suggested to/ });
    expect(list()).toHaveLength(2);
    const reference = () => within(screen.getByRole("group", { name: "Link kinds" })).getByRole("checkbox", { name: "Reference" });
    await user.click(reference());
    await waitFor(() => expect(screen.queryByTestId(/^suggested:/)).not.toBeInTheDocument());
    expect(list()).toHaveLength(0);
    await user.click(reference());
    await screen.findByTestId("suggested:REFERENCES:ADD:10:11");
    expect(screen.getByTestId("suggested:REFERENCES:REMOVE:10:11")).toBeInTheDocument();
    for (const [, init] of overlayCalls(fetchMock)) expect(JSON.parse(String(init?.body))).toEqual({ level: "TABLE", nodeIds: [10, 11] });
  });

  test("the switch is remembered and is in the address; a link that says nothing about it opens with what is remembered", async () => {
    const user = userEvent.setup();
    setup([ADD]);
    const { unmount } = renderGraph();
    await screen.findByTestId("node:10");
    await user.click(toggle());
    await waitFor(() => expect(location()).toContain("suggestedLinks=true"));
    expect(localStorage.getItem(KEY)).toBe("true");
    unmount();
    renderGraph();
    await waitFor(() => expect(toggle()).toBeChecked());
    await screen.findByTestId("suggested:REFERENCES:ADD:10:11");
  });

  test("a link that says it opens with it, or without it, whatever is remembered, and keeps what is remembered", async () => {
    localStorage.setItem(KEY, "true");
    const fetchMock = setup([ADD]);
    renderGraph("/graph?suggestedLinks=false");
    await screen.findByTestId("node:10");
    expect(toggle()).not.toBeChecked();
    expect(overlayCalls(fetchMock)).toHaveLength(0);
    expect(localStorage.getItem(KEY)).toBe("true");
  });

  test("a suggested line lies above the confirmed one it follows, so that a click on it is the suggested line's", async () => {
    const user = userEvent.setup();
    setup([REMOVE, ADD]);
    renderGraph();
    await screen.findByTestId("node:10");
    await user.click(toggle());
    const removal = await screen.findByTestId("suggested:REFERENCES:REMOVE:10:11");
    const confirmed = screen.getByTestId("edge:10>11");
    // What decides a click is the stacking and the width of what can be hit; the stub keeps both as they were given.
    expect(Number(removal.dataset.z)).toBeGreaterThan(Number(confirmed.dataset.z));
    expect(Number(removal.dataset.hit)).toBeGreaterThanOrEqual(Number(confirmed.dataset.hit));
    expect(Number(screen.getByTestId("suggested:REFERENCES:ADD:10:11").dataset.z)).toBeGreaterThan(Number(confirmed.dataset.z));
    await user.click(removal);
    await waitFor(() => expect(new URL(location() ?? "", "http://x").searchParams.get("linkAction")).toBe("REMOVE"));
  });

  test("the legend of the suggested lines and the notes are laid over the canvas, not in the page above it, so nothing moves when they come", async () => {
    const user = userEvent.setup();
    setup([ADD]);
    renderGraph();
    await screen.findByTestId("node:10");
    const confirmedLegend = screen.getByRole("list", { name: "Legend" });
    await user.click(toggle());
    const legend = await screen.findByText("+ Suggested addition");
    const overlay = screen.getByTestId("graph-overlay");
    expect(overlay).toContainElement(legend);
    expect(overlay.style.position).toBe("absolute");
    expect(overlay.style.pointerEvents).toBe("none");
    // The page's own legend keeps its row as it was: the confirmed kinds only.
    expect(within(confirmedLegend).queryByText(/Suggested/)).not.toBeInTheDocument();
    expect(within(confirmedLegend).getAllByRole("listitem")).toHaveLength(3);
    // The hints are a tooltip, not a second line of text.
    expect(legend.closest("[title]")).toHaveAttribute("title", "a link an agent suggested; nobody has confirmed it");
    expect(screen.queryByText("a link an agent suggested; nobody has confirmed it")).not.toBeInTheDocument();
  });

  test("a refetch that fails draws no lines that are no longer known to be so", async () => {
    const user = userEvent.setup();
    let fail = false;
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    setup([ADD], [
      {
        method: "POST",
        match: "/api/v1/graph/suggested-links",
        respond: () => (fail ? jsonResponse(500, { title: "boom" }) : jsonResponse(200, { level: "TABLE", lines: [ADD], truncated: false })),
      },
    ]);
    renderGraph("/graph", queryClient);
    await screen.findByTestId("node:10");
    await user.click(toggle());
    await screen.findByTestId("suggested:REFERENCES:ADD:10:11");
    fail = true;
    await queryClient.invalidateQueries({ queryKey: ["graph", "suggestedLinks"] });
    await screen.findByText("The suggested links could not be loaded. The graph is as it was.");
    expect(screen.queryByTestId("suggested:REFERENCES:ADD:10:11")).not.toBeInTheDocument();
    expect(screen.queryByRole("region", { name: "Suggested links" })).not.toBeInTheDocument();
    expect(screen.getByTestId("edge:10>11")).toBeInTheDocument();
    fail = false;
    await user.click(screen.getByRole("button", { name: "Try again" }));
    await screen.findByTestId("suggested:REFERENCES:ADD:10:11");
  });

  test("when the server cut the lines at its limit, a quiet note says that only the busiest are shown", async () => {
    const user = userEvent.setup();
    setup([ADD], [
      {
        method: "POST",
        match: "/api/v1/graph/suggested-links",
        respond: () => jsonResponse(200, { level: "TABLE", lines: [ADD], truncated: true }),
      },
    ]);
    renderGraph();
    await screen.findByTestId("node:10");
    await user.click(toggle());
    const note = await screen.findByText("There are more suggested lines than are shown: only the busiest ones are.");
    expect(screen.getByTestId("graph-overlay")).toContainElement(note);
    expect(note.closest("[role='status']")).not.toBeNull();
    expect(screen.getByTestId("suggested:REFERENCES:ADD:10:11")).toBeInTheDocument();
  });

  test("a lineage line is drawn the way the data flows, like the confirmed ones", async () => {
    const user = userEvent.setup();
    setup([LINEAGE]);
    renderGraph();
    await screen.findByTestId("node:10");
    await user.click(toggle());
    // 11 is derived from 10: the arrow runs from 10 to 11, but the line is told by what it says.
    expect(await screen.findByTestId("suggested:DERIVED_FROM:ADD:11:10")).toHaveTextContent("+2");
  });

  test("the lines are also a list of links, for the keyboard and the screen reader, each to the suggestions behind it", async () => {
    const user = userEvent.setup();
    setup([ADD, REMOVE, LINEAGE]);
    renderGraph();
    await screen.findByTestId("node:10");
    await user.click(toggle());
    const list = await screen.findByRole("region", { name: "Suggested links" });
    const links = within(list).getAllByRole("link");
    expect(links.map((link) => link.textContent)).toEqual([
      "invoices to customers: Reference, suggested to add, 3 suggestions",
      "invoices to customers: Reference, suggested to remove, 1 suggestion",
      "customers to invoices: Lineage, suggested to add, 2 suggestions",
    ]);
    expect(links[0]).toHaveAttribute("href", "/suggestions?linkFromId=10&linkToId=11&linkKind=REFERENCES&linkAction=ADD");
    expect(links[1]).toHaveAttribute("href", "/suggestions?linkFromId=10&linkToId=11&linkKind=REFERENCES&linkAction=REMOVE");
    expect(links[2]).toHaveAttribute("href", "/suggestions?linkFromId=11&linkToId=10&linkKind=DERIVED_FROM&linkAction=ADD");
    // Nothing is decided there: no button that approves or rejects.
    expect(within(list).queryByRole("button")).not.toBeInTheDocument();
  });

  test("a click on a line opens the suggestions behind it, and nothing is sent", async () => {
    const user = userEvent.setup();
    const fetchMock = setup([ADD]);
    renderGraph();
    await screen.findByTestId("node:10");
    await user.click(toggle());
    await user.click(await screen.findByTestId("suggested:REFERENCES:ADD:10:11"));
    // (This harness has no routes, so the graph page that stays mounted adds its own parameter to the address.)
    await waitFor(() => expect(new URL(location() ?? "", "http://x").pathname).toBe("/suggestions"));
    expect(Object.fromEntries(new URL(location() ?? "", "http://x").searchParams)).toMatchObject({
      linkFromId: "10",
      linkToId: "11",
      linkKind: "REFERENCES",
      linkAction: "ADD",
    });
    expect(fetchMock.mock.calls.filter(([, init]) => init?.method === "PUT" || init?.method === "DELETE")).toEqual([]);
  });

  test("a click on a confirmed line is not one on a suggested line", async () => {
    const user = userEvent.setup();
    setup([ADD]);
    renderGraph();
    await screen.findByTestId("node:10");
    await user.click(toggle());
    await screen.findByTestId("suggested:REFERENCES:ADD:10:11");
    await user.click(screen.getByTestId("edge:10>11"));
    expect(location()).toContain("/graph");
  });

  test("where the lines cannot be had the graph stays as it is, with a quiet note and a way to try again", async () => {
    const user = userEvent.setup();
    let fail = true;
    setup([ADD], [
      {
        method: "POST",
        match: "/api/v1/graph/suggested-links",
        respond: () => (fail ? jsonResponse(500, { title: "boom" }) : jsonResponse(200, { level: "TABLE", lines: [ADD], truncated: false })),
      },
    ]);
    renderGraph();
    await screen.findByTestId("node:10");
    await user.click(toggle());
    const note = await screen.findByText("The suggested links could not be loaded. The graph is as it was.");
    expect(note.closest("[role='status']")).not.toBeNull();
    expect(screen.getByTestId("graph-overlay")).toContainElement(note);
    expect(screen.getByTestId("node:10")).toBeInTheDocument();
    expect(screen.getByTestId("edge:10>11")).toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    fail = false;
    await user.click(screen.getByRole("button", { name: "Try again" }));
    await screen.findByTestId("suggested:REFERENCES:ADD:10:11");
    expect(screen.queryByText("The suggested links could not be loaded. The graph is as it was.")).not.toBeInTheDocument();
  });

  test("while they load there is a quiet note, and the graph is already there", async () => {
    const user = userEvent.setup();
    let release: () => void = () => undefined;
    const held = new Promise<void>((resolve) => (release = resolve));
    setup([ADD], [
      {
        method: "POST",
        match: "/api/v1/graph/suggested-links",
        respond: async () => {
          await held;
          return jsonResponse(200, { level: "TABLE", lines: [ADD], truncated: false });
        },
      },
    ]);
    renderGraph();
    await screen.findByTestId("node:10");
    await user.click(toggle());
    const looking = await screen.findByText("Looking for suggested links…");
    expect(screen.getByTestId("graph-overlay")).toContainElement(looking);
    expect(screen.getByTestId("node:10")).toBeInTheDocument();
    release();
    await screen.findByTestId("suggested:REFERENCES:ADD:10:11");
    expect(screen.queryByText("Looking for suggested links…")).not.toBeInTheDocument();
  });

  test("a line that leads to a node that is not on the canvas is not drawn, and a graph without nodes asks nothing", async () => {
    const user = userEvent.setup();
    const fetchMock = setup([{ ...ADD, targetId: 99 }, REMOVE]);
    renderGraph();
    await screen.findByTestId("node:10");
    await user.click(toggle());
    await screen.findByTestId("suggested:REFERENCES:REMOVE:10:11");
    expect(screen.queryByTestId("suggested:REFERENCES:ADD:10:99")).not.toBeInTheDocument();
    expect(overlayCalls(fetchMock)).toHaveLength(1);
  });

  test("an empty graph asks nothing even with the switch on", async () => {
    localStorage.setItem(KEY, "true");
    const fetchMock = setup([ADD], [{ match: "/api/v1/graph", respond: () => jsonResponse(200, graph({ nodes: [], edges: [], total: 0 })) }]);
    renderGraph();
    await screen.findByText("Nothing to show for these filters.");
    expect(overlayCalls(fetchMock)).toHaveLength(0);
  });

  test("columns are listed with their table", async () => {
    localStorage.setItem(KEY, "true");
    const columns = graph({
      level: "COLUMN",
      nodes: [
        graphNode({ id: 20, kind: "COLUMN", name: "customer_id", tableId: 10, tableName: "invoices" }),
        graphNode({ id: 21, kind: "COLUMN", name: "id", tableId: 11, tableName: "customers" }),
      ],
      edges: [graphEdge({ sourceId: 20, targetId: 21 })],
    });
    setup([{ sourceId: 20, targetId: 21, kind: "REFERENCES", action: "ADD", count: 1 }], [
      { match: "/api/v1/graph", respond: () => jsonResponse(200, columns) },
    ]);
    renderGraph("/graph?level=COLUMN");
    const list = await screen.findByRole("region", { name: "Suggested links" });
    expect(within(list).getByRole("link")).toHaveTextContent("invoices.customer_id to customers.id: Reference, suggested to add, 1 suggestion");
  });
});
