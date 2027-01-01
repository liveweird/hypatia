import { StrictMode } from "react";
import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { act, fireEvent, screen, waitFor, within } from "@testing-library/react";
import { QueryClient } from "@tanstack/react-query";
import Graph from "./Graph";
import type { Graph as GraphData } from "../api/graph";
import type { KeptGraphPosition } from "../api/graphPositions";
import { assetDetail, graph, graphNode } from "../test/graphFixtures";
import { page } from "../test/assetFixtures";
import { classification } from "../test/databaseFixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { renderWithProviders } from "../test/render";
import { fitBoundsCalls, stubCanvas } from "../test/reactFlowStub";
import { FakeWorker } from "../test/fakeWorker";
import { showSuccessToast } from "../utils/toast";

vi.mock("@xyflow/react", () => import("../test/reactFlowStub"));
vi.mock("../components/QueryEditor", () => ({ default: () => null }));
vi.mock("../utils/toast", () => ({ showSuccessToast: vi.fn() }));

const POSITIONS = "/api/v1/graph/positions";
const TOAST = "The tables of this database now stay where they are. “Back to automatic layout” puts them back.";

const place = (assetId: number, x: number, y: number, databaseId = 1): KeptGraphPosition => ({ assetId, databaseId, x, y });

/** A server that keeps what it is told, beside one graph that a test may change. */
function serve({ kept = [], extra = [] }: { kept?: KeptGraphPosition[]; extra?: MockRoute[] } = {}) {
  const server = { graph: graph() as GraphData, kept: [...kept] };
  const fetchMock = mockFetch([
    ...extra,
    { match: POSITIONS, respond: () => jsonResponse(200, { level: "TABLE", positions: server.kept }) },
    { match: POSITIONS, method: "POST", respond: () => new Response(null, { status: 204 }) },
    { match: POSITIONS, method: "DELETE", respond: () => new Response(null, { status: 204 }) },
    { match: "/api/v1/graph", respond: () => jsonResponse(200, server.graph) },
    { match: "/api/v1/assets/10", respond: { status: 200, body: assetDetail({ id: 10, kind: "TABLE", name: "invoices" }) } },
    { match: "/api/v1/query/vocabulary", respond: { status: 200, body: { labels: [], relationships: [], examples: [] } } },
    { match: "/api/v1/databases", respond: { status: 200, body: page([]) } },
    { match: "/api/v1/classifications", respond: { status: 200, body: { items: [classification()] } } },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  const requests = (method: string) =>
    fetchMock.mock.calls.filter(([url, init]) => String(url).startsWith(POSITIONS) && (init?.method ?? "GET") === method);
  return {
    server,
    reads: () => requests("GET").length,
    saved: () => requests("POST").map(([, init]) => (JSON.parse(String(init?.body)) as { positions: Omit<KeptGraphPosition, "databaseId">[] }).positions),
    forgotten: () => requests("DELETE").map(([url]) => String(url)),
  };
}

const box = (id: number) => screen.getByTestId(`node:${id}`);
const at = (id: number) => ({ x: Number(box(id).getAttribute("data-x")), y: Number(box(id).getAttribute("data-y")) });
const resetButton = () => screen.getByRole("button", { name: "Back to automatic layout" });
const onlyLinked = () => screen.getByRole("switch", { name: "Only linked" });
const withOrders = (data: GraphData): GraphData => graph({ nodes: [...data.nodes, graphNode({ id: 12, name: "orders" })], total: 3 });
/** An answer that never comes. */
const never = () => new Promise<Response>(() => {});
/** Longer than a save waits before it is sent. */
const settle = () => act(() => new Promise((resolve) => setTimeout(resolve, 800)));

/** Draws the graph and waits until its boxes can be dragged. */
async function draw() {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  renderWithProviders(<Graph />, { route: "/graph", queryClient: client });
  await waitFor(() => expect(box(10)).toHaveAttribute("data-draggable", "true"), { timeout: 3000 });
  return client;
}

/** A drag from where the box is by (dx, dy). */
function drag(id: number, dx: number, dy: number) {
  const from = at(id);
  const to = { x: from.x + dx, y: from.y + dy };
  act(() => {
    stubCanvas.hold(String(id), to);
  });
  act(() => stubCanvas.letGo(String(id), to));
  return to;
}

const posted = () => FakeWorker.instances.flatMap((worker) => worker.posted);
/** The layout worker answers what it was last asked. */
const layOut = () => act(() => FakeWorker.instances.at(-1)!.answer());

/** As `draw`, the layout made by a worker that answers when the test says. */
async function drawWithWorker() {
  vi.stubGlobal("Worker", FakeWorker);
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  renderWithProviders(<Graph />, { route: "/graph", queryClient: client });
  await waitFor(() => expect(posted()).toHaveLength(1));
  layOut();
  await waitFor(() => expect(box(10)).toHaveAttribute("data-draggable", "true"));
  return client;
}

/** Makes the page ask for its graph again, as coming back to the window does. */
async function refetch(client: QueryClient) {
  await act(() => client.refetchQueries({ queryKey: ["graph"] }));
}

describe("arranging the graph", () => {
  beforeEach(() => {
    localStorage.clear();
    FakeWorker.reset();
    localStorage.setItem("hypatia.auth.token", "fake-token");
    localStorage.setItem("hypatia.auth.userId", "1");
    fitBoundsCalls.length = 0;
    vi.mocked(showSuccessToast).mockClear();
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  test("the first drop keeps the box and the rest of its database and says so, a later one the box alone", async () => {
    const { saved } = serve();
    await draw();
    const other = at(11);
    const to = drag(10, 300, 200);
    expect(at(10)).toEqual(to);
    expect(at(11)).toEqual(other);
    expect(showSuccessToast).not.toHaveBeenCalled();
    await waitFor(() => expect(showSuccessToast).toHaveBeenCalledWith(TOAST), { timeout: 3000 });
    expect(saved()).toHaveLength(1);
    expect(saved()[0]).toEqual([
      { assetId: 10, x: Math.round(to.x), y: Math.round(to.y) },
      { assetId: 11, x: Math.round(other.x), y: Math.round(other.y) },
    ]);

    const next = drag(11, 0, 90);
    await waitFor(() => expect(saved()).toHaveLength(2), { timeout: 3000 });
    expect(saved()[1]).toEqual([{ assetId: 11, x: Math.round(next.x), y: Math.round(next.y) }]);
    expect(showSuccessToast).toHaveBeenCalledTimes(1);
  });

  test("a click opens the panel and saves nothing; the click that ends a drag opens none", async () => {
    const user = userEvent.setup();
    const { saved } = serve({ kept: [place(10, 0, 0), place(11, 0, 200)] });
    await draw();
    drag(10, 40, 40);
    fireEvent.click(box(11));
    act(() => stubCanvas.select("11"));
    expect(screen.queryByRole("region", { name: "Details of customers" })).not.toBeInTheDocument();
    await waitFor(() => expect(saved()).toHaveLength(1), { timeout: 3000 });

    await user.click(box(11));
    expect(screen.getByRole("region", { name: "Details of customers" })).toBeInTheDocument();
    expect(box(11)).toHaveAttribute("data-selected", "true");
    await settle();
    expect(saved()).toHaveLength(1);
  });

  test("a drag that ends where it began saves nothing", async () => {
    const { saved } = serve();
    await draw();
    const from = at(10);
    // The box comes to rest where it was.
    act(() => {
      stubCanvas.hold("10", { x: from.x + 90, y: from.y });
    });
    act(() => stubCanvas.letGo("10", from));
    // The pointer lets go where it took hold, the box some pixels off, as a drag starts only after those.
    fireEvent.pointerDown(box(10), { clientX: 50, clientY: 60 });
    act(() => {
      stubCanvas.hold("10", { x: from.x + 90, y: from.y });
    });
    act(() => stubCanvas.letGo("10", { x: from.x - 5, y: from.y - 3 }, { x: 52, y: 61 }));
    expect(at(10)).toEqual(from);
    await settle();
    expect(saved()).toEqual([]);
    expect(showSuccessToast).not.toHaveBeenCalled();
  });

  test("draws the kept boxes where they were left, under StrictMode too", async () => {
    serve({ kept: [place(10, 700, 300), place(11, 20, 500)] });
    renderWithProviders(
      <StrictMode>
        <Graph />
      </StrictMode>,
      { route: "/graph" },
    );
    await waitFor(() => expect(box(10)).toHaveAttribute("data-draggable", "true"), { timeout: 3000 });
    expect([at(10), at(11)]).toEqual([
      { x: 700, y: 300 },
      { x: 20, y: 500 },
    ]);
  });

  test("a newer graph after a drop moves nothing and does not fit the view again", async () => {
    const { server, reads, saved } = serve();
    server.graph = graph({
      nodes: [graphNode(), graphNode({ id: 11, name: "customers" }), graphNode({ id: 20, name: "contacts", databaseId: 2, databaseName: "crm" })],
      total: 3,
    });
    const client = await draw();
    await waitFor(() => expect(fitBoundsCalls).toHaveLength(1));
    // The second database is moved; a reload would stack it first.
    drag(20, 500, -40);
    const before = [at(10), at(11), at(20)];
    await refetch(client);
    expect([at(10), at(11), at(20)]).toEqual(before);

    server.graph = { ...server.graph, nodes: [...server.graph.nodes, graphNode({ id: 12, name: "orders" })], total: 4 };
    await refetch(client);
    await waitFor(() => expect(screen.getByTestId("node:12")).toBeInTheDocument());
    expect([at(10), at(11), at(20)]).toEqual(before);
    expect(at(12).x).toBeGreaterThan(Math.max(...before.map((p) => p.x)));
    expect(fitBoundsCalls).toHaveLength(1);
    expect(reads()).toBe(1);
    await waitFor(() => expect(saved()).toHaveLength(1), { timeout: 3000 });
  });

  test("a newer graph waits for the box that is held to be let go", async () => {
    const { server, saved } = serve();
    const client = await draw();
    const from = at(10);
    const to = { x: from.x + 120, y: from.y + 80 };
    act(() => {
      stubCanvas.hold("10", to);
    });
    server.graph = graph({ nodes: [...server.graph.nodes, graphNode({ id: 12, name: "orders" })], total: 3 });
    await refetch(client);
    expect(screen.queryByTestId("node:12")).not.toBeInTheDocument();
    expect(at(10)).toEqual(to);
    act(() => stubCanvas.letGo("10", to));
    await waitFor(() => expect(screen.getByTestId("node:12")).toBeInTheDocument());
    expect(at(10)).toEqual(to);
    await waitFor(() => expect(saved()).toHaveLength(1), { timeout: 3000 });
  });

  test("an arrow key and the buttons of the panel save like a drop", async () => {
    const user = userEvent.setup();
    const { saved } = serve({ kept: [place(10, 100, 100), place(11, 100, 300)] });
    await draw();
    act(() => stubCanvas.nudge("10", { x: 105, y: 100 }));
    await waitFor(() => expect(saved()).toEqual([[{ assetId: 10, x: 105, y: 100 }]]), { timeout: 3000 });

    await user.click(box(11));
    const panel = screen.getByRole("region", { name: "Details of customers" });
    const move = within(panel).getByRole("group", { name: "Move" });
    await user.click(within(move).getByRole("button", { name: "Move down" }));
    await user.click(within(move).getByRole("button", { name: "Move right" }));
    await user.click(within(move).getByRole("button", { name: "Move up" }));
    await user.click(within(move).getByRole("button", { name: "Move left" }));
    await user.click(within(move).getByRole("button", { name: "Move down" }));
    expect(at(11)).toEqual({ x: 100, y: 340 });
    expect(screen.getByText("Node moved down. New position: x 100, y 340.")).toHaveAttribute("aria-live", "assertive");
    await user.click(within(move).getByRole("button", { name: "Move left" }));
    expect(screen.getByText("Node moved left. New position: x 60, y 340.")).toBeInTheDocument();
    await user.click(within(move).getByRole("button", { name: "Move right" }));
    expect(screen.getByText("Node moved right. New position: x 100, y 340.")).toBeInTheDocument();
    await user.click(within(move).getByRole("button", { name: "Move up" }));
    expect(screen.getByText("Node moved up. New position: x 100, y 300.")).toBeInTheDocument();
    await user.click(within(move).getByRole("button", { name: "Move down" }));
    await waitFor(() => expect(saved().at(-1)).toEqual([{ assetId: 11, x: 100, y: 340 }]), { timeout: 3000 });
  });

  test("selecting a box from React Flow's own tab stop opens its panel", async () => {
    serve();
    await draw();
    act(() => stubCanvas.select("11"));
    expect(screen.getByRole("region", { name: "Details of customers" })).toBeInTheDocument();
    expect(box(11)).toHaveAttribute("data-selected", "true");
  });

  test("says in the page's language what the keys do and where a box went", async () => {
    serve();
    await draw();
    const labels = stubCanvas.ariaLabels();
    expect(labels["node.a11yDescription.default"]).toBe("Press Enter or space to select a node. The arrow keys then move it, further with Shift.");
    const moved = labels["node.a11yDescription.ariaLiveMessage"]!;
    expect(["left", "right", "up", "down"].map((direction) => moved({ direction, x: 1, y: 2 }))).toEqual([
      "Node moved left. New position: x 1, y 2.",
      "Node moved right. New position: x 1, y 2.",
      "Node moved up. New position: x 1, y 2.",
      "Node moved down. New position: x 1, y 2.",
    ]);
  });

  test("asks before it goes back to the automatic layout, naming the boxes that are not on screen", async () => {
    const user = userEvent.setup();
    const { forgotten } = serve({ kept: [place(10, 700, 300), place(99, 0, 0), place(50, 0, 0, 7)] });
    await draw();
    expect(resetButton()).not.toHaveAttribute("aria-disabled");
    await user.click(resetButton());
    const dialog = await screen.findByRole("dialog", { name: "Go back to the automatic layout?" });
    expect(dialog).toHaveTextContent("Nodes whose position will be forgotten: 2. Of these, not on screen now: 1. This cannot be undone.");
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await settle();
    expect(forgotten()).toEqual([]);
    expect(at(10)).toEqual({ x: 700, y: 300 });

    await user.click(resetButton());
    await user.click(await screen.findByRole("button", { name: "Forget positions" }));
    await waitFor(() => expect(forgotten()).toEqual(["/api/v1/graph/positions?level=TABLE&databaseId=1"]), { timeout: 3000 });
    await waitFor(() => expect(at(10)).not.toEqual({ x: 700, y: 300 }));
    expect(resetButton()).toHaveAttribute("aria-disabled", "true");
    expect(resetButton()).toHaveAccessibleDescription("Nothing shown here is arranged yet. Move a node to arrange it.");
    await user.click(resetButton());
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });

  test("a graph around one asset stays automatic, reads no positions and says so", async () => {
    const user = userEvent.setup();
    const { reads, saved } = serve({ kept: [place(10, 700, 300)] });
    renderWithProviders(<Graph />, { route: "/graph?focusId=10" });
    expect(await screen.findByTestId("node:10")).toHaveAttribute("data-draggable", "false");
    expect(screen.getByText("Around one asset the layout is automatic, so nodes cannot be moved.")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Back to automatic layout" })).not.toBeInTheDocument();
    expect(at(10)).not.toEqual({ x: 700, y: 300 });
    await user.click(box(10));
    expect(screen.queryByRole("button", { name: "Move down" })).not.toBeInTheDocument();
    expect(box(10)).toHaveAttribute("data-selected", "false");
    expect(stubCanvas.ariaLabels()["node.a11yDescription.default"]).toBe("Press Enter or space to select a node.");
    expect([reads(), saved().length]).toEqual([0, 0]);
  });

  test("slow positions do not hold the graph back, and boxes wait for them to be moved", async () => {
    let answer = (_: Response) => {};
    serve({ extra: [{ match: POSITIONS, respond: () => new Promise<Response>((resolve) => (answer = resolve)) }] });
    renderWithProviders(<Graph />, { route: "/graph" });
    expect(await screen.findByTestId("node:10", undefined, { timeout: 3000 })).toHaveAttribute("data-draggable", "false");
    expect(resetButton()).toHaveAccessibleDescription("Your arrangement is still being read.");
    const drawn = at(10);

    await act(async () => answer(jsonResponse(200, { level: "TABLE", positions: [] })));
    await waitFor(() => expect(box(10)).toHaveAttribute("data-draggable", "true"));
    expect(at(10)).toEqual(drawn);
    expect(fitBoundsCalls).toHaveLength(1);
  });

  test("positions that cannot be read leave the graph automatic, with a note and another try", async () => {
    const user = userEvent.setup();
    let broken = true;
    serve({
      extra: [
        {
          match: POSITIONS,
          respond: () => (broken ? jsonResponse(500, {}) : jsonResponse(200, { level: "TABLE", positions: [place(10, 700, 300)] })),
        },
      ],
    });
    renderWithProviders(<Graph />, { route: "/graph" });
    expect(await screen.findByText("Your arrangement could not be loaded, so nodes cannot be moved.")).toBeInTheDocument();
    expect(await screen.findByTestId("node:10")).toHaveAttribute("data-draggable", "false");
    expect(resetButton()).toHaveAccessibleDescription("Your arrangement could not be loaded.");

    broken = false;
    await user.click(screen.getByRole("button", { name: "Try again" }));
    await waitFor(() => expect(at(10)).toEqual({ x: 700, y: 300 }));
    expect(screen.queryByText("Your arrangement could not be loaded, so nodes cannot be moved.")).not.toBeInTheDocument();
  });

  test.each([
    ["a failure", 500, {}, "Your arrangement could not be saved."],
    [
      "a busy answer",
      409,
      { type: "urn:hypatia:database-busy", databases: [] },
      "Your arrangement could not be saved.",
    ],
    [
      "a full level",
      409,
      { type: "urn:hypatia:graph-position-limit" },
      "You have kept as many positions as one level takes. Put a database back to the automatic layout to make room.",
    ],
  ])("a save that ends in %s says so and can be tried again", async (_, status, body, message) => {
    const user = userEvent.setup();
    let refuse = true;
    const { saved } = serve({
      extra: [{ match: POSITIONS, method: "POST", respond: () => (refuse ? jsonResponse(status, body) : new Response(null, { status: 204 })) }],
    });
    await draw();
    const to = drag(10, 200, 100);
    expect(await screen.findByText(message, undefined, { timeout: 3000 })).toBeInTheDocument();
    expect(at(10)).toEqual(to);
    // Nothing is said to stay where it is before the server has it.
    expect(showSuccessToast).not.toHaveBeenCalled();

    refuse = false;
    await user.click(screen.getByRole("button", { name: "Try again" }));
    await waitFor(() => expect(screen.queryByText(message)).not.toBeInTheDocument());
    expect(showSuccessToast).toHaveBeenCalledTimes(1);
    expect(saved()).toHaveLength(2);
    expect(saved()[1]).toEqual(saved()[0]);
  });

  test("a finger drags no box, and moves one with the buttons", async () => {
    const original = window.matchMedia.bind(window);
    vi.spyOn(window, "matchMedia").mockImplementation((query) =>
      query === "(pointer: coarse)" ? { ...original(query), matches: true, addEventListener: () => {}, removeEventListener: () => {} } : original(query),
    );
    const user = userEvent.setup();
    const { saved } = serve({ kept: [place(10, 100, 100)] });
    renderWithProviders(<Graph />, { route: "/graph" });
    await waitFor(() => expect(at(10)).toEqual({ x: 100, y: 100 }));
    expect(box(10)).toHaveAttribute("data-draggable", "false");
    expect(stubCanvas.ariaLabels()["node.a11yDescription.default"]).toBe("Press Enter or space to select a node.");
    await user.click(box(10));
    await user.click(screen.getByRole("button", { name: "Move down" }));
    expect(at(10)).toEqual({ x: 100, y: 140 });
    await waitFor(() => expect(saved()).toHaveLength(1), { timeout: 3000 });
  });

  test("another level is another arrangement, read and kept on its own", async () => {
    const user = userEvent.setup();
    const { server, reads } = serve({ kept: [place(10, 700, 300), place(11, 700, 500)] });
    await draw();
    server.graph = graph({ level: "SCHEMA", nodes: [graphNode({ id: 5, kind: "SCHEMA", name: "public", schemaId: null })], edges: [] });
    server.kept = [];
    await user.click(screen.getByRole("radio", { name: "Schemas" }));
    await waitFor(() => expect(screen.getByTestId("node:5")).toHaveAttribute("data-draggable", "true"), { timeout: 3000 });
    expect(reads()).toBe(2);
    drag(5, 100, 0);
    const toast = "The schemas of this database now stay where they are. “Back to automatic layout” puts them back.";
    await waitFor(() => expect(showSuccessToast).toHaveBeenCalledWith(toast), { timeout: 3000 });
    expect(fitBoundsCalls.at(-1)).toEqual(["5"]);
  });

  test("a drag that is called off puts the box back and leaves the canvas as it was", async () => {
    const { saved } = serve({ kept: [place(10, 100, 100), place(11, 100, 300)] });
    await draw();
    act(() => {
      stubCanvas.hold("10", { x: 400, y: 100 });
    });
    await act(async () => stubCanvas.callOff("10", { x: 400, y: 100 }));
    expect(at(10)).toEqual({ x: 100, y: 100 });
    // A second finger on the same box makes React Flow say it again.
    await act(async () => stubCanvas.callOff("10", { x: 400, y: 100 }));
    expect(at(10)).toEqual({ x: 100, y: 100 });
    fireEvent.click(box(11));
    expect(screen.getByRole("region", { name: "Details of customers" })).toBeInTheDocument();
    fireEvent.keyDown(box(10), { key: "ArrowRight" });
    act(() => stubCanvas.nudge("10", { x: 105, y: 100 }));
    await waitFor(() => expect(saved()).toEqual([[{ assetId: 10, x: 105, y: 100 }]]), { timeout: 3000 });
  });

  test.each([
    ["press", () => fireEvent.pointerDown(box(11), { isPrimary: true })],
    ["key", () => fireEvent.keyDown(box(11), { key: "a" })],
  ])("a drag that ends without a word is over by the next %s", async (_, next) => {
    serve({ kept: [place(10, 100, 100), place(11, 100, 300)] });
    await draw();
    act(() => {
      stubCanvas.hold("10", { x: 400, y: 100 });
    });
    // A second finger and a key that only changes another are no end of it.
    fireEvent.pointerDown(box(11), { isPrimary: false });
    fireEvent.keyDown(box(11), { key: "Shift" });
    expect(at(10)).toEqual({ x: 400, y: 100 });
    next();
    expect(at(10)).toEqual({ x: 100, y: 100 });
    fireEvent.click(box(11));
    expect(screen.getByRole("region", { name: "Details of customers" })).toBeInTheDocument();
  });

  test("Escape on a box closes the panel and never opens one", async () => {
    serve();
    await draw();
    const panel = () => screen.queryByRole("region", { name: /^Details of/ });
    fireEvent.keyDown(box(11), { key: "Escape" });
    expect(panel()).not.toBeInTheDocument();
    fireEvent.click(box(11));
    fireEvent.keyDown(box(11), { key: "Escape" });
    expect(panel()).not.toBeInTheDocument();
    fireEvent.click(box(11));
    fireEvent.keyDown(box(10), { key: "Escape" });
    expect(panel()).not.toBeInTheDocument();
    // The other keys still select from React Flow's own tab stop.
    fireEvent.keyDown(box(10), { key: "Enter" });
    expect(panel()).toHaveAccessibleName("Details of invoices");
  });

  test("the reset button does not call a graph that is not there yet unarranged", async () => {
    let answer = (_: Response) => {};
    let asked = 0;
    serve({
      extra: [
        {
          match: "/api/v1/graph",
          respond: () => (++asked === 1 ? new Promise<Response>((resolve) => (answer = resolve)) : never()),
        },
      ],
    });
    renderWithProviders(<Graph />, { route: "/graph" });
    await waitFor(() => expect(resetButton()).toHaveAccessibleDescription("The graph is not ready yet."), { timeout: 3000 });
    await act(async () => answer(jsonResponse(200, graph())));
    await waitFor(() => expect(resetButton()).toHaveAccessibleDescription(/Nothing shown here is arranged yet/), { timeout: 3000 });
    fireEvent.click(onlyLinked());
    await waitFor(() => expect(resetButton()).toHaveAccessibleDescription("The graph is not ready yet."));
  });

  test("the picture of the level before is dimmed while the positions of the next are read", async () => {
    serve({ extra: [{ match: /positions\?level=SCHEMA/, respond: never }] });
    await draw();
    // The canvas itself: the page's own dimming, of a graph that is still being read, is around it.
    const canvas = () => screen.getByTestId("flow").closest(".mantine-Paper-root");
    expect(canvas()).not.toHaveAttribute("aria-busy");
    fireEvent.click(screen.getByRole("radio", { name: "Schemas" }));
    await waitFor(() => expect(canvas()).toHaveAttribute("aria-busy", "true"), { interval: 20 });
    expect(canvas()).toHaveStyle({ opacity: "0.5" });
    await waitFor(() => expect(canvas()).not.toHaveAttribute("aria-busy"), { timeout: 3000 });
  });

  test("with nothing arranged a newer graph is laid out and fitted as it always was", async () => {
    const { server } = serve();
    const client = await draw();
    await waitFor(() => expect(fitBoundsCalls).toHaveLength(1));
    server.graph = withOrders(server.graph);
    await refetch(client);
    await waitFor(() => expect(fitBoundsCalls).toHaveLength(2));
  });

  test("another filter is another picture: it is not held, and it is fitted", async () => {
    serve({ kept: [place(10, 700, 300)] });
    await draw();
    await waitFor(() => expect(fitBoundsCalls).toHaveLength(1));
    fireEvent.click(onlyLinked());
    await waitFor(() => expect(fitBoundsCalls).toHaveLength(2));
  });

  test("nothing is laid out from a graph that is being replaced", async () => {
    serve({
      kept: [place(10, 700, 300), place(11, 700, 500)],
      extra: [
        { match: /positions\?level=SCHEMA/, respond: { status: 500, body: {} } },
        { match: /\/graph\?.*level=SCHEMA/, respond: never },
      ],
    });
    await draw();
    fireEvent.click(screen.getByRole("radio", { name: "Schemas" }));
    await screen.findByText("Your arrangement could not be loaded, so nodes cannot be moved.");
    expect(at(10)).toEqual({ x: 700, y: 300 });
  });

  test("a picture that is being replaced is not moved, also where it is the one asked for", async () => {
    let hang = false;
    serve({ extra: [{ match: "/api/v1/graph", respond: () => (hang ? never() : jsonResponse(200, graph())) }] });
    const client = await drawWithWorker();
    fireEvent.click(onlyLinked());
    await waitFor(() => expect(posted()).toHaveLength(2));
    // Back to the first picture, which the cache has let go of meanwhile: the second stands in while it is read again.
    client.removeQueries({ queryKey: ["graph"], type: "inactive" });
    hang = true;
    fireEvent.click(onlyLinked());
    await waitFor(() => expect(box(10).closest('[aria-busy="true"]')).not.toBeNull());
    expect(box(10)).toHaveAttribute("data-draggable", "false");
  });

  test("the picture before is not moved while the next one is laid out", async () => {
    serve();
    await drawWithWorker();
    fireEvent.click(onlyLinked());
    await waitFor(() => expect(posted()).toHaveLength(2));
    expect(box(10)).toHaveAttribute("data-draggable", "false");
    layOut();
    await waitFor(() => expect(box(10)).toHaveAttribute("data-draggable", "true"));
  });

  test("after a reset the boxes wait for the automatic layout to be moved again", async () => {
    const user = userEvent.setup();
    serve({ kept: [place(10, 700, 300), place(11, 700, 500)] });
    vi.stubGlobal("Worker", FakeWorker);
    await draw();
    await user.click(resetButton());
    await user.click(await screen.findByRole("button", { name: "Forget positions" }));
    await waitFor(() => expect(posted()).toHaveLength(1));
    expect(box(10)).toHaveAttribute("data-draggable", "false");
    expect(at(10)).toEqual({ x: 700, y: 300 });
    layOut();
    await waitFor(() => expect(box(10)).toHaveAttribute("data-draggable", "true"));
    await settle();
  });

  test("the canvas stays while a box that is new to it is laid out", async () => {
    const { server } = serve({ kept: [place(10, 700, 300), place(11, 700, 500)] });
    vi.stubGlobal("Worker", FakeWorker);
    const client = await draw();
    server.graph = withOrders(server.graph);
    await refetch(client);
    await waitFor(() => expect(posted()).toHaveLength(1));
    expect(screen.queryByText("Laying out the graph…")).not.toBeInTheDocument();
    expect(at(10)).toEqual({ x: 700, y: 300 });
    layOut();
    await waitFor(() => expect(screen.getByTestId("node:12")).toBeInTheDocument());
  });

  test("a move made while a newer graph is laid out stays", async () => {
    const { server, saved } = serve({ kept: [place(10, 700, 300), place(11, 700, 500)] });
    vi.stubGlobal("Worker", FakeWorker);
    const client = await draw();
    server.graph = withOrders(server.graph);
    await refetch(client);
    await waitFor(() => expect(posted()).toHaveLength(1));
    act(() => stubCanvas.nudge("10", { x: 900, y: 300 }));
    layOut();
    await waitFor(() => expect(screen.getByTestId("node:12")).toBeInTheDocument());
    expect(at(10)).toEqual({ x: 900, y: 300 });
    await waitFor(() => expect(saved()).toHaveLength(1), { timeout: 3000 });
  });

  test("a first drop stays, also when a newer graph was laid out while the box was held", async () => {
    const { server, saved } = serve();
    const client = await drawWithWorker();
    server.graph = withOrders(server.graph);
    await refetch(client);
    await waitFor(() => expect(posted()).toHaveLength(2));
    const from = at(10);
    const to = { x: from.x + 500, y: from.y + 300 };
    act(() => {
      stubCanvas.hold("10", to);
    });
    layOut();
    act(() => stubCanvas.letGo("10", to));
    expect(at(10)).toEqual(to);
    await waitFor(() => expect(posted()).toHaveLength(3));
    layOut();
    await waitFor(() => expect(screen.getByTestId("node:12")).toBeInTheDocument());
    expect(at(10)).toEqual(to);
    expect(fitBoundsCalls).toHaveLength(1);
    await waitFor(() => expect(saved()).toHaveLength(1), { timeout: 3000 });
  });
});
