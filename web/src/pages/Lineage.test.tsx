import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { act, fireEvent, screen, waitFor, within } from "@testing-library/react";
import { useLocation } from "react-router-dom";
import { QueryClient } from "@tanstack/react-query";
import Lineage from "./Lineage";
import { asset, inheritedOwner, ownerRef, page, ref } from "../test/assetFixtures";
import { classificationRef, database } from "../test/databaseFixtures";
import { FakeWorker } from "../test/fakeWorker";
import { assetDetail } from "../test/graphFixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { filterParams, savedFilter, savedFilterRoutes } from "../test/savedFilterFixtures";
import { lineage, lineageColumn, lineageLink, lineageLinkDetail, lineageTable, shopLineage, shopLineagePaths } from "../test/lineageFixtures";
import { renderWithProviders } from "../test/render";
import type { Lineage as LineageAnswer } from "../api/lineage";
import { LAYOUT_DEADLINE_MS } from "../hooks/useGraphLayoutWorker";
import { fitBoundsCalls, fitBoundsViews, setViewportCalls, stubViewport } from "../test/reactFlowStub";
import { LINEAGE_NODE_WIDTH } from "../utils/lineageGraph";
import { showSuccessToast } from "../utils/toast";

// React Flow needs DOM measurement happy-dom cannot give: the shared stub draws the real node faces as a list.
vi.mock("@xyflow/react", () => import("../test/reactFlowStub"));
vi.mock("../utils/toast", () => ({ showSuccessToast: vi.fn() }));

function Location() {
  const location = useLocation();
  return <output data-testid="location">{location.pathname + location.search}</output>;
}

/** The answer of the server to a focus: the table in the middle is the one asked for. */
const answering = (answer: LineageAnswer) => (url: string) => {
  const focus = new URL(url, "http://x").searchParams.get("focusId");
  return jsonResponse(200, { ...answer, focusId: focus === null ? null : Number(focus) });
};

function setup(extra: MockRoute[] = [], answer: LineageAnswer = shopLineage()) {
  const fetchMock = mockFetch([
    ...extra,
    { match: "/api/v1/lineage", respond: answering(answer) },
    { match: "/api/v1/saved-filters", respond: () => jsonResponse(200, page([])) },
    { match: "/api/v1/lineage/paths", respond: () => jsonResponse(200, shopLineagePaths()) },
    { match: "/api/v1/databases", respond: { status: 200, body: page([database({ id: 1, name: "shop" })]) } },
    // The schemas of a chosen database, which the hook that drops a gone database reads along with the databases.
    { match: /\/api\/v1\/assets\?.*kind=SCHEMA/, respond: () => jsonResponse(200, page([])) },
    {
      match: /\/api\/v1\/assets\/\d+$/,
      respond: () =>
        jsonResponse(200, assetDetail({ ...asset(), owner: null, inheritedOwner: { owner: ownerRef(), from: { id: 5, kind: "SCHEMA", name: "public" }, source: "HAND" }, classifications: [classificationRef()] })),
    },
    { match: /\/api\/v1\/links\/\d+$/, respond: () => jsonResponse(200, lineageLinkDetail({ createdByName: "Alice", note: "Summed nightly" })) },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}

type Setup = ReturnType<typeof setup>;

const urls = (fetchMock: Setup) => fetchMock.mock.calls.map(([url]) => String(url));
const lineageCalls = (fetchMock: Setup) => urls(fetchMock).filter((url) => url.startsWith("/api/v1/lineage?"));
const pathCalls = (fetchMock: Setup) => urls(fetchMock).filter((url) => url.startsWith("/api/v1/lineage/paths?"));
const asked = (fetchMock: Setup) => new URL(lineageCalls(fetchMock).at(-1) ?? "", "http://x").searchParams;

function renderPage(route = "/lineage", { portals = false } = {}) {
  return renderWithProviders(
    <>
      <Lineage />
      <Location />
    </>,
    { route, portals },
  );
}

const address = () => new URL(screen.getByTestId("location").textContent ?? "", "http://x").searchParams;
const headerName = (name: string) => new RegExp(`^${name} \\S+ Sources: `);
const header = (name: string) => screen.getByRole("button", { name: headerName(name) });
/** A table in one of the side lists: named by its name and its place. */
const entryName = (name: string) => new RegExp(`^${name} shop\\.public$`);
const edge = (id: string) => document.querySelector<HTMLElement>(`[data-edge-id="${id}"]`);
const box = (name: string) => document.querySelector<HTMLElement>(`[data-table="${name}"]`)!;
const row = (table: string, column: string) => within(box(table)).getByRole("button", { name: new RegExp(`^${column} `) });
const drawn = () => screen.findByRole("button", { name: headerName("orders") });
/** The controls above the picture, which take the keyboard when something near them goes: what holds the steps. */
const controls = () => screen.getByRole("group", { name: "Steps towards the sources" }).parentElement;

/** The shop with more sources and results of `order_totals.items_total` than are shown, and more tables on both sides. */
const cut = () => {
  const shop = shopLineage();
  const tables = shop.tables.map((table) =>
    table.id === 3
      ? {
          ...table,
          derivedFrom: 3,
          feeds: 2,
          columns: table.columns.map((c) => (c.id === 33 ? { ...c, derivedFrom: 3, feeds: 4 } : c)),
        }
      : table,
  );
  return { ...shop, tables };
};

/** A source of `order_items.quantity` is not shown, and `order_items` is not upstream of `orders`, the focus. */
const beside = (): LineageAnswer => {
  const shop = shopLineage();
  const tables = shop.tables.map((table) =>
    table.id === 2 ? { ...table, derivedFrom: 1, columns: table.columns.map((c) => (c.id === 22 ? { ...c, derivedFrom: 1 } : c)) } : table,
  );
  return { ...shop, tables };
};

describe("Lineage page", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.useRealTimers();
  });

  test("the overview asks with nothing and draws the tables, their columns and the lines from source to result", async () => {
    const fetchMock = setup();
    renderPage();
    await drawn();
    expect(lineageCalls(fetchMock)).toEqual(["/api/v1/lineage?"]);
    expect(header("order_totals")).toHaveAccessibleName("order_totals shop.public Sources: 2, results: 1.");
    expect(row("order_totals", "items_total")).toHaveTextContent("numeric");
    expect(edge("c:11:31")).toHaveAttribute("data-source-handle", "out:11");
    expect(edge("c:11:31")).toHaveAttribute("data-testid", "edge:1>3");
    expect(edge("c:11:31")).toHaveAttribute("data-dash", "8 4");
    expect(screen.getByText(/A line points in the direction the data flows/)).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Clear focus" })).not.toBeInTheDocument();
  });

  test("a database from the address is asked for", async () => {
    const fetchMock = setup();
    renderPage("/lineage?databaseId=1");
    await drawn();
    expect(asked(fetchMock).get("databaseId")).toBe("1");
  });

  test("a focus asks for its steps, three each way, without the database and never with the column", async () => {
    const fetchMock = setup();
    renderPage("/lineage?focusId=3&databaseId=1&columnId=33");
    await drawn();
    expect(Object.fromEntries(asked(fetchMock))).toEqual({ focusId: "3", upstream: "3", downstream: "3" });
    expect(lineageCalls(fetchMock).some((url) => url.includes("columnId"))).toBe(false);
    expect(screen.getByText("Focus: order_totals")).toBeInTheDocument();
    await userEvent.setup().click(screen.getByRole("button", { name: /^Filters/ }));
    expect(screen.getByText("While a table is in focus, the database filter does not apply.")).toBeInTheDocument();
  });

  test("the steppers change the address and the request, and say why they are off at their ends", async () => {
    const user = userEvent.setup();
    const shop = shopLineage();
    // The sources of `order_totals` are not all here, so there is more upstream; nothing more downstream.
    const fetchMock = setup([], { ...shop, tables: shop.tables.slice(2), flows: [shop.flows[2]], links: shop.links.slice(6) });
    renderPage("/lineage?focusId=4&upstream=1&downstream=0");
    await screen.findByRole("button", { name: headerName("order_totals") });
    const down = screen.getByRole("button", { name: "One step fewer towards the results" });
    expect(down).toHaveAttribute("aria-disabled", "true");
    expect(down).toHaveAccessibleDescription("0 steps is the fewest");
    expect(down).not.toBeDisabled();
    await user.click(down);
    expect(address().get("downstream")).toBe("0");
    const further = screen.getByRole("button", { name: "One more step towards the results" });
    expect(further).toHaveAttribute("aria-disabled", "true");
    expect(further).toHaveAccessibleDescription("Nothing further towards the results");
    await user.click(further);
    expect(address().get("downstream")).toBe("0");

    await user.click(screen.getByRole("button", { name: "One more step towards the sources" }));
    await waitFor(() => expect(asked(fetchMock).get("upstream")).toBe("2"));
    expect(address().get("upstream")).toBe("2");
    await user.click(screen.getByRole("button", { name: "One step fewer towards the sources" }));
    await waitFor(() => expect(address().get("upstream")).toBe("1"));
  });

  test("ten steps is the most", async () => {
    setup();
    renderPage("/lineage?focusId=3&upstream=10");
    await drawn();
    const more = screen.getByRole("button", { name: "One more step towards the sources" });
    expect(more).toHaveAttribute("aria-disabled", "true");
    expect(more).toHaveAccessibleDescription("10 steps is the most");
  });

  test("the side list names where flows start and end, is searched by the whole path, and a choice puts a table in focus", async () => {
    const user = userEvent.setup();
    const fetchMock = setup();
    renderPage();
    await drawn();
    const starts = screen.getByRole("region", { name: "Starting points" });
    const ends = screen.getByRole("region", { name: "End points" });
    // Named by what is shown; what a press does is said after it.
    expect(within(starts).getByRole("button", { name: entryName("orders") })).toHaveAccessibleDescription("Focus on orders");
    expect(within(starts).getByRole("button", { name: entryName("order_items") })).toBeInTheDocument();
    const search = screen.getByRole("textbox", { name: "Search these tables" });
    await user.type(search, "public.customer");
    expect(within(starts).getByText("No table matches.")).toBeInTheDocument();
    await user.click(within(ends).getByRole("button", { name: entryName("customer_totals") }));
    await waitFor(() => expect(asked(fetchMock).get("focusId")).toBe("4"));
    expect(address().get("focusId")).toBe("4");
    expect(await screen.findByText("Focus: customer_totals")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Clear focus" }));
    await waitFor(() => expect(address().has("focusId")).toBe(false));
  });

  test("the side list counts what it does not list, and says when there is no start or end", async () => {
    const results = Array.from({ length: 103 }, (_, i) => lineageTable({ id: i + 2, name: `view_${i}`, derivedFrom: 1 }));
    setup([], lineage({ tables: [lineageTable({ id: 1, derivedFrom: 1, feeds: 1 }), ...results] }));
    renderPage();
    expect(await screen.findByText("Not listed: 3. Search to find them.")).toBeInTheDocument();
    expect(within(screen.getByRole("region", { name: "Starting points" })).getByText("None among the tables shown.")).toBeInTheDocument();
  });

  test.each([
    ["/lineage", "No lineage in the catalog yet", /Lineage is read from the views/],
    ["/lineage?databaseId=1", "No flow touches this database", /Clear the filter/],
  ])("an empty answer for %s says so", async (route, label, hint) => {
    setup([], lineage());
    renderPage(route);
    expect(await screen.findByText(label)).toBeInTheDocument();
    expect(screen.getByText(hint)).toBeInTheDocument();
  });

  test("a focused table without lineage says so", async () => {
    setup([], lineage({ tables: [lineageTable({ id: 7, name: "lonely" })] }));
    renderPage("/lineage?focusId=7");
    expect(await screen.findByText("lonely has no lineage")).toBeInTheDocument();
  });

  test.each([
    [404, "The focused table is not in the catalog", "It was removed, or its database left the catalog."],
    [400, "The lineage could not be loaded", "Lineage is drawn for tables and columns, not for a database or a schema."],
  ])("a focus answered with %s says why and can be cleared", async (status, title, text) => {
    const user = userEvent.setup();
    setup([{ match: /focusId=99/, respond: () => jsonResponse(status, { title: "no" }) }]);
    renderPage("/lineage?focusId=99");
    const alert = (await screen.findByText(title)).closest<HTMLElement>('[role="alert"]')!;
    expect(within(alert).getByText(text)).toBeInTheDocument();
    expect(address().get("focusId")).toBe("99");
    await user.click(within(alert).getByRole("button", { name: "Clear focus" }));
    await waitFor(() => expect(address().has("focusId")).toBe(false));
    await drawn();
  });

  test("a failed load says so", async () => {
    setup([{ match: "/api/v1/lineage", respond: () => jsonResponse(500, {}) }]);
    renderPage();
    expect(await screen.findByText("The lineage could not be loaded")).toBeInTheDocument();
  });

  test("says what was left out: tables, flows, links", async () => {
    const answer = shopLineage({ truncated: true, total: 1200, linksTruncated: true });
    setup([], answer);
    renderPage();
    await drawn();
    expect(screen.getByText(/Showing 4 of 1,200 tables/)).toBeInTheDocument();
    expect(screen.getByText(/not all of their column links were loaded/)).toBeInTheDocument();
  });

  test("says when it is the flows that were cut", async () => {
    setup([], shopLineage({ truncated: true }));
    renderPage();
    await drawn();
    expect(screen.getByText(/Not every flow between these tables is drawn/)).toBeInTheDocument();
  });

  test("above sixty tables draws boxes and says why", async () => {
    const tables = Array.from({ length: 61 }, (_, i) =>
      lineageTable({ id: i + 1, name: `t${i}`, derivedFrom: i === 0 ? 0 : 1, columns: [lineageColumn({ id: 1000 + i })] }),
    );
    setup([], lineage({ tables, flows: [{ fromId: 1, toId: 2, tableLinks: 0, columnLinks: 1 }] }));
    renderPage();
    await screen.findByRole("button", { name: headerName("t0") });
    expect(screen.getByText(/With more than 60 tables on screen, columns are not drawn/)).toBeInTheDocument();
    expect(edge("t:1:2")).toHaveTextContent("×1");
    expect(within(box("t0")).getByText("Columns in lineage: 1")).toBeInTheDocument();
  });

  test("asks before it lays out very many tables, and offers no coarser level", async () => {
    const user = userEvent.setup();
    const tables = Array.from({ length: 301 }, (_, i) => lineageTable({ id: i + 1, name: `t${i}` }));
    setup([], lineage({ tables }));
    renderPage();
    const gate = await screen.findByRole("region", { name: "Large graph" });
    expect(within(gate).getByText(/Nodes: 301/)).toBeInTheDocument();
    expect(within(gate).queryByRole("button", { name: "Show top level" })).not.toBeInTheDocument();
    await user.click(within(gate).getByRole("button", { name: "Show everything" }));
    await waitFor(() => expect(screen.getByTestId("flow")).toHaveAttribute("data-virtualized", "true"), { timeout: 10_000 });
  });

  test("very many tables shown in full stay shown when the same question is answered again", async () => {
    const user = userEvent.setup();
    const tables = Array.from({ length: 301 }, (_, i) => lineageTable({ id: i + 1, name: `t${i}` }));
    let answer = lineage({ tables });
    setup([{ match: "/api/v1/lineage", respond: (url) => answering(answer)(url) }]);
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    renderWithProviders(<Lineage />, { route: "/lineage", queryClient });
    const gate = await screen.findByRole("region", { name: "Large graph" });
    await user.click(within(gate).getByRole("button", { name: "Show everything" }));
    await waitFor(() => expect(screen.getByTestId("flow")).toBeInTheDocument(), { timeout: 10_000 });
    answer = lineage({ tables: [{ ...tables[0]!, name: "renamed" }, ...tables.slice(1)] });
    await act(() => queryClient.invalidateQueries({ queryKey: ["graph"] }));
    await waitFor(() => expect(document.querySelector('[data-table="renamed"]')).not.toBeNull(), { timeout: 10_000 });
    expect(screen.queryByRole("region", { name: "Large graph" })).not.toBeInTheDocument();
  });

  test("a layout that does not finish offers another try", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    FakeWorker.reset();
    vi.stubGlobal("Worker", FakeWorker);
    setup();
    renderPage();
    expect(await screen.findByText("Laying out the graph…")).toBeInTheDocument();
    await vi.advanceTimersByTimeAsync(LAYOUT_DEADLINE_MS);
    expect(await screen.findByText("The graph layout did not finish")).toBeInTheDocument();
    await userEvent.setup({ advanceTimers: vi.advanceTimersByTime }).click(screen.getByRole("button", { name: "Try again" }));
    await waitFor(() => expect(FakeWorker.instances.at(-1)?.posted).toHaveLength(1));
    FakeWorker.instances.at(-1)?.answer();
    expect(await screen.findByTestId("flow")).toBeInTheDocument();
  });

  test("a database that is not in the catalog is left out of the address, with the note", async () => {
    const fetchMock = setup();
    renderPage("/lineage?databaseId=77");
    expect(await screen.findByRole("note")).toBeInTheDocument();
    await waitFor(() => expect(address().has("databaseId")).toBe(false));
    await waitFor(() => expect(asked(fetchMock).has("databaseId")).toBe(false));
  });

  test("a remembered database that is gone is forgotten", async () => {
    localStorage.setItem("hypatia.viewSettings.lineage.filter.databaseId", "77");
    const fetchMock = setup();
    renderPage();
    await waitFor(() => expect(address().has("databaseId")).toBe(false));
    await waitFor(() => expect(asked(fetchMock).has("databaseId")).toBe(false));
    await drawn();
  });

  test("choosing a database in the filters narrows the flows", async () => {
    const user = userEvent.setup();
    const fetchMock = setup();
    renderPage();
    await drawn();
    await user.click(screen.getByRole("button", { name: /^Filters/ }));
    await user.click(screen.getByRole("combobox", { name: "Database" }));
    await user.click(await screen.findByRole("option", { name: "shop" }));
    await waitFor(() => expect(asked(fetchMock).get("databaseId")).toBe("1"));
    expect(address().get("databaseId")).toBe("1");
  });

  describe("the path of a column", () => {
    test("a click lights it, says what it holds, and a second click puts it out", async () => {
      const user = userEvent.setup();
      setup();
      renderPage();
      await drawn();
      await user.click(row("order_totals", "items_total"));
      expect(address().get("columnId")).toBe("33");
      expect(screen.getByText("The path of order_totals.items_total is lit. Source columns: 1, result columns: 1.")).toBeInTheDocument();
      expect(row("order_totals", "items_total")).toHaveAttribute("aria-pressed", "true");
      expect(row("order_items", "quantity")).toHaveAttribute("data-path", "on");
      expect(row("customer_totals", "spent")).toHaveAttribute("data-path", "on");
      expect(row("orders", "id")).toHaveAttribute("data-path", "off");
      expect(box("orders")).toHaveAttribute("data-path", "off");
      expect(box("order_items")).toHaveAttribute("data-path", "on");
      expect(edge("c:22:33")).toHaveAttribute("data-class", "lineage-lit");
      expect(edge("c:11:31")).toHaveAttribute("data-opacity", "0.2");
      // Picking a column opens no panel.
      expect(screen.queryByRole("region", { name: /Details of/ })).not.toBeInTheDocument();
      expect(screen.queryByRole("button", { name: /^Focus on .* to follow it/ })).not.toBeInTheDocument();

      await user.click(row("order_totals", "items_total"));
      await waitFor(() => expect(address().has("columnId")).toBe(false));
      expect(row("orders", "id")).toHaveAttribute("data-path", "none");
    });

    test("comes from the address alone and is cleared from its own line", async () => {
      const user = userEvent.setup();
      setup();
      renderPage("/lineage?columnId=33");
      await drawn();
      expect(screen.getByText(/The path of order_totals.items_total is lit/)).toBeInTheDocument();
      await user.click(screen.getByRole("button", { name: "Clear the path" }));
      await waitFor(() => expect(address().has("columnId")).toBe(false));
    });

    test("that leaves the picture where nothing can be opened offers one more step where that brings something", async () => {
      const user = userEvent.setup();
      // A cut answer: nothing more can be opened.
      const fetchMock = setup([], { ...cut(), truncated: true });
      renderPage("/lineage?focusId=3&columnId=33");
      await drawn();
      expect(screen.queryByRole("button", { name: /^Follow the path: / })).not.toBeInTheDocument();
      // Its own name: the stepper's button is another control.
      await user.click(screen.getByRole("button", { name: "Follow the path one step further towards the sources" }));
      await waitFor(() => expect(asked(fetchMock).get("upstream")).toBe("4"));
      await user.click(screen.getByRole("button", { name: "Follow the path one step further towards the results" }));
      await waitFor(() => expect(asked(fetchMock).get("downstream")).toBe("4"));
    });

    test("where no step brings anything and nothing can be opened, offers the table that has more", async () => {
      const user = userEvent.setup();
      const fetchMock = setup([], { ...beside(), truncated: true });
      renderPage("/lineage?focusId=1&columnId=33");
      await drawn();
      expect(screen.queryByRole("button", { name: /^Follow the path/ })).not.toBeInTheDocument();
      expect(screen.getByRole("button", { name: "One more step towards the sources" })).toHaveAttribute("aria-disabled", "true");
      await user.click(screen.getByRole("button", { name: "Focus on order_items to follow it" }));
      await waitFor(() => expect(asked(fetchMock).get("focusId")).toBe("2"));
      expect(address().get("columnId")).toBe("33");
    });

    test("at the most steps there are, with nothing to open, offers a focus instead", async () => {
      setup([], { ...cut(), truncated: true });
      renderPage("/lineage?focusId=1&columnId=33&upstream=10&downstream=10");
      await drawn();
      expect(screen.queryByRole("button", { name: /^Follow the path/ })).not.toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Focus on order_totals to follow it" })).toBeInTheDocument();
    });

    test("that leaves the overview offers to focus its table, keeping the column", async () => {
      const user = userEvent.setup();
      const shop = shopLineage();
      const tables = shop.tables.map((table) =>
        table.id === 3 ? { ...table, columns: table.columns.map((c) => (c.id === 33 ? { ...c, derivedFrom: 3 } : c)) } : table,
      );
      const fetchMock = setup([], { ...shop, tables });
      renderPage("/lineage?columnId=33");
      await drawn();
      await user.click(screen.getByRole("button", { name: "Focus on order_totals to follow it" }));
      await waitFor(() => expect(asked(fetchMock).get("focusId")).toBe("3"));
      expect(address().get("columnId")).toBe("33");
    });

    test("that is not on screen is said so, and can be dropped", async () => {
      const user = userEvent.setup();
      setup();
      renderPage("/lineage?columnId=999");
      expect(await screen.findByText("The picked column is not on screen")).toBeInTheDocument();
      await user.click(screen.getByRole("button", { name: "Clear the path" }));
      await waitFor(() => expect(screen.queryByText("The picked column is not on screen")).not.toBeInTheDocument());
    });

    const long = () => {
      const columns = (base: number, side: "feeds" | "derivedFrom") =>
        Array.from({ length: 12 }, (_, i) => lineageColumn({ id: base + i, name: `c${i}`, [side]: 1 }));
      return lineage({
        tables: [
          lineageTable({ id: 1, name: "orders", feeds: 1, columns: columns(100, "feeds") }),
          lineageTable({ id: 2, name: "result", derivedFrom: 1, columns: columns(200, "derivedFrom") }),
        ],
        flows: [{ fromId: 1, toId: 2, tableLinks: 0, columnLinks: 12 }],
        links: Array.from({ length: 12 }, (_, i) => lineageLink(i + 1, 100 + i, 200 + i, { fromTableId: 1, toTableId: 2 })),
      });
    };

    test("from the address opens the table it is hidden in, and lights the 'more' row of the other", async () => {
      const user = userEvent.setup();
      setup([], long());
      renderPage("/lineage?columnId=111");
      await drawn();
      await waitFor(() => expect(row("orders", "c11")).toHaveAttribute("data-path", "on"));
      expect(within(box("result")).getByRole("button", { name: "2 more columns" })).toHaveAttribute("data-path", "on");
      // Closing the table again keeps it closed, and its row now stands for the lit column.
      await user.click(within(box("orders")).getByRole("button", { name: "Show fewer columns" }));
      expect(within(box("orders")).getByRole("button", { name: "2 more columns" })).toHaveAttribute("data-path", "on");
      await user.click(within(box("orders")).getByRole("button", { name: "2 more columns" }));
      expect(row("orders", "c11")).toBeInTheDocument();
    });

    test("is picked from the panel of a table, which can show all of its columns", async () => {
      const user = userEvent.setup();
      setup([], long());
      renderPage();
      await drawn();
      await user.click(header("result"));
      const panel = screen.getByRole("region", { name: "Details of result" });
      await user.click(within(panel).getByRole("button", { name: "Show all its columns in the picture" }));
      expect(row("result", "c11")).toBeInTheDocument();
      await user.click(within(panel).getByRole("button", { name: "Show fewer columns" }));
      expect(within(box("result")).queryByRole("button", { name: /^c11 / })).not.toBeInTheDocument();
      await user.click(within(panel).getByRole("button", { name: /^c11/ }));
      expect(address().get("columnId")).toBe("211");
      await waitFor(() => expect(row("result", "c11")).toHaveAttribute("aria-pressed", "true"));
      expect(within(panel).getByRole("button", { name: /^c11/ })).toHaveAttribute("aria-pressed", "true");
    });
  });

  describe("the panel", () => {
    test("of a table says its facts and leads four ways", async () => {
      const user = userEvent.setup();
      const fetchMock = setup();
      renderPage();
      await drawn();
      await user.click(header("order_totals"));
      expect(header("order_totals")).toHaveAttribute("aria-pressed", "true");
      const panel = screen.getByRole("region", { name: "Details of order_totals" });
      expect(panel).toHaveFocus();
      expect(panel).toHaveTextContent("shop.public · View");
      expect(within(panel).getByText("Derived from tables: 2")).toBeInTheDocument();
      expect(within(panel).getByText("Feeds tables: 1")).toBeInTheDocument();
      expect(await within(panel).findByText("Owner: Payments squad")).toBeInTheDocument();
      expect(within(panel).getByText(classificationRef().name)).toBeInTheDocument();
      expect(within(panel).getByRole("link", { name: "Open" })).toHaveAttribute("href", "/assets/3");
      expect(within(panel).getByRole("link", { name: "Show in graph" })).toHaveAttribute("href", "/graph?focusId=3");
      const paths = () => within(panel).getByRole("link", { name: "Where the data ends up" });
      expect(paths()).toHaveAttribute("href", "/lineage?view=paths&fromId=3&filters=none");
      // It follows the picked column where that is one of this table's.
      await user.click(within(panel).getByRole("button", { name: /^items_total/ }));
      expect(paths()).toHaveAttribute("href", "/lineage?view=paths&level=COLUMN&fromId=33&filters=none");
      await user.click(within(panel).getByRole("button", { name: /^items_total/ }));
      // A picked column of another table is not this panel's to follow: the link leads from the table.
      await user.click(row("orders", "id"));
      expect(paths()).toHaveAttribute("href", "/lineage?view=paths&fromId=3&filters=none");
      await user.click(row("orders", "id"));
      await user.click(within(panel).getByRole("button", { name: "Focus here" }));
      await waitFor(() => expect(asked(fetchMock).get("focusId")).toBe("3"));
      expect(screen.queryByRole("region", { name: /Details of/ })).not.toBeInTheDocument();

      // The table in focus cannot be focused again, and says so without losing the focus of the keyboard.
      await user.click(await screen.findByRole("button", { name: headerName("order_totals") }));
      const again = within(screen.getByRole("region", { name: "Details of order_totals" })).getByRole("button", { name: "Focus here" });
      expect(again).toHaveAttribute("aria-disabled", "true");
      expect(again).toHaveAccessibleDescription("This table is already in focus.");
      expect(again).not.toBeDisabled();
      const calls = lineageCalls(fetchMock).length;
      await user.click(again);
      expect(lineageCalls(fetchMock)).toHaveLength(calls);
    });

    test("of a table names the owner that Toadie gives it, before the one above", async () => {
      const user = userEvent.setup();
      const toadieOwner = { owner: ownerRef({ name: "Ledger team" }), team: { identifier: "ledger", title: "Ledger" } };
      setup([{ match: /\/api\/v1\/assets\/\d+$/, respond: () => jsonResponse(200, assetDetail({ ...asset(), toadieOwner, inheritedOwner: inheritedOwner() })) }]);
      renderPage();
      await user.click(await drawn());
      expect(await screen.findByText("Owner: Ledger team")).toBeInTheDocument();
    });

    test("says when the owner cannot be read", async () => {
      const user = userEvent.setup();
      setup([{ match: /\/api\/v1\/assets\/1$/, respond: () => jsonResponse(500, {}) }]);
      renderPage();
      await user.click(await drawn());
      expect(await screen.findByText("Owner and classifications could not be loaded")).toBeInTheDocument();
    });

    test("opens by Enter on a header, and gives the focus back when closed by the button or by Escape", async () => {
      const user = userEvent.setup();
      setup();
      renderPage();
      await drawn();
      header("orders").focus();
      await user.keyboard("{Enter}");
      expect(screen.getByRole("region", { name: "Details of orders" })).toHaveFocus();
      await user.click(screen.getByRole("button", { name: "Close details" }));
      await waitFor(() => expect(header("orders")).toHaveFocus());
      await user.keyboard(" ");
      expect(screen.getByRole("region", { name: "Details of orders" })).toHaveFocus();
      await user.keyboard("{Escape}");
      expect(screen.queryByRole("region", { name: "Details of orders" })).not.toBeInTheDocument();
      await waitFor(() => expect(header("orders")).toHaveFocus());
    });

    test("closes when the empty canvas is clicked", async () => {
      const user = userEvent.setup();
      setup();
      renderPage();
      await user.click(await drawn());
      await user.click(screen.getByTestId("pane"));
      expect(screen.queryByRole("region", { name: "Details of orders" })).not.toBeInTheDocument();
    });

    test("of a line between columns says what happens to the data, who says so and the note, asked once", async () => {
      const user = userEvent.setup();
      const fetchMock = setup();
      renderPage();
      await drawn();
      await user.click(edge("c:11:31")!);
      const panel = screen.getByRole("region", { name: "Flow from orders.id to order_totals.order_id" });
      expect(panel).toHaveTextContent("What happens to the data: Copied as is");
      expect(panel).toHaveTextContent("Who says so: From the database");
      await waitFor(() => expect(panel).toHaveTextContent("From the database, Alice"));
      expect(panel).toHaveTextContent("Note: Summed nightly");
      await user.click(screen.getByRole("button", { name: "Close details" }));
      await user.click(edge("c:11:31")!);
      expect(urls(fetchMock).filter((url) => url === "/api/v1/links/2")).toHaveLength(1);
    });

    test.each([
      [404, "This link is no longer in the catalog."],
      [500, "The details of this link could not be loaded"],
    ])("of a link answered with %s says so", async (status, text) => {
      const user = userEvent.setup();
      setup([{ match: /\/api\/v1\/links\/\d+$/, respond: () => jsonResponse(status, {}) }]);
      renderPage();
      await drawn();
      await user.click(edge("c:11:31")!);
      expect(await screen.findByText(text)).toBeInTheDocument();
    });

    test("of a link without a note says so", async () => {
      const user = userEvent.setup();
      setup([{ match: /\/api\/v1\/links\/\d+$/, respond: () => jsonResponse(200, lineageLinkDetail({ transformation: null })) }]);
      renderPage();
      await drawn();
      await user.click(edge("c:21:31")!);
      expect(await screen.findByText("No note.")).toBeInTheDocument();
      expect(screen.getByText(/What happens to the data: Not stated/)).toBeInTheDocument();
    });

    test("is reached through the list of flows: the flow, its table links, a pair and back", async () => {
      const user = userEvent.setup();
      setup();
      renderPage();
      await drawn();
      const toggle = screen.getByRole("button", { name: "Flows shown (3)" });
      expect(toggle).toHaveAttribute("aria-expanded", "false");
      expect(screen.queryByRole("button", { name: /column links/ })).not.toBeInTheDocument();
      await user.click(toggle);
      expect(toggle).toHaveAttribute("aria-expanded", "true");
      await user.click(screen.getByRole("button", { name: "orders to order_totals, column links: 2" }));
      const flow = screen.getByRole("region", { name: "Flow from orders to order_totals" });
      expect(flow).toHaveFocus();
      expect(within(flow).getByText("Between the tables")).toBeInTheDocument();
      expect(within(flow).getByText("Between their columns: 2")).toBeInTheDocument();
      await user.click(within(flow).getByRole("button", { name: "id to order_id" }));
      const pair = screen.getByRole("region", { name: "Flow from orders.id to order_totals.order_id" });
      expect(pair).toHaveFocus();
      await user.click(within(pair).getByRole("button", { name: "Back to the flow" }));
      expect(screen.getByRole("region", { name: "Flow from orders to order_totals" })).toBeInTheDocument();
      await user.click(screen.getByRole("button", { name: "Close details" }));
      await waitFor(() => expect(screen.getByRole("button", { name: "orders to order_totals, column links: 2" })).toHaveFocus());
    });

    test("of a line whose column links are not all loaded says how many are", async () => {
      const user = userEvent.setup();
      const shop = shopLineage();
      setup([], { ...shop, linksTruncated: true, flows: [{ fromId: 1, toId: 3, tableLinks: 1, columnLinks: 7 }] });
      renderPage();
      await drawn();
      await user.click(edge("t:1:3")!);
      expect(screen.getByRole("region", { name: "Flow from orders to order_totals" })).toHaveTextContent(
        "Only 2 of 7 column links are loaded.",
      );
    });
  });

  describe("the focus and the column", () => {
    test("focusing another table drops the column, from the list and from the panel; clearing the focus keeps it", async () => {
      const user = userEvent.setup();
      setup();
      renderPage("/lineage?columnId=33");
      await drawn();
      await user.click(within(screen.getByRole("region", { name: "End points" })).getByRole("button", { name: entryName("customer_totals") }));
      await waitFor(() => expect(address().get("focusId")).toBe("4"));
      expect(address().has("columnId")).toBe(false);

      await user.click(row("order_totals", "items_total"));
      expect(address().get("columnId")).toBe("33");
      await user.click(await screen.findByRole("button", { name: "Clear focus" }));
      await waitFor(() => expect(address().has("focusId")).toBe(false));
      expect(address().get("columnId")).toBe("33");

      await user.click(header("order_items"));
      await user.click(within(screen.getByRole("region", { name: "Details of order_items" })).getByRole("button", { name: "Focus here" }));
      await waitFor(() => expect(address().get("focusId")).toBe("2"));
      expect(address().has("columnId")).toBe(false);
    });

    test("a button that takes itself away leaves the keyboard on the controls above the picture", async () => {
      const user = userEvent.setup();
      setup();
      renderPage("/lineage?focusId=3&columnId=33");
      await drawn();
      const controls = screen.getByText(/A line points in the direction/).closest('[tabindex="-1"]');
      await user.click(screen.getByRole("button", { name: "Clear the path" }));
      await waitFor(() => expect(controls).toHaveFocus());
      await user.click(screen.getByRole("button", { name: "Clear focus" }));
      await waitFor(() => expect(screen.queryByText("Focus: order_totals")).not.toBeInTheDocument());
      expect(controls).toHaveFocus();
    });

    test("so does the one of a column that is not on screen, and of a focus that failed", async () => {
      const user = userEvent.setup();
      setup([{ match: /focusId=99/, respond: () => jsonResponse(404, {}) }]);
      renderPage("/lineage?columnId=999");
      await drawn();
      const controls = screen.getByText(/A line points in the direction/).closest('[tabindex="-1"]');
      await user.click(screen.getByRole("button", { name: "Clear the path" }));
      await waitFor(() => expect(controls).toHaveFocus());
    });
  });

  describe("what is chosen", () => {
    test("marks its lines, also off a lit path", async () => {
      const user = userEvent.setup();
      setup();
      renderPage("/lineage?columnId=33");
      await drawn();
      expect(edge("c:11:31")).toHaveAttribute("data-opacity", "0.2");
      await user.click(screen.getByRole("button", { name: "Flows shown (3)" }));
      await user.click(screen.getByRole("button", { name: "orders to order_totals, column links: 2" }));
      expect(edge("c:11:31")).toHaveAttribute("data-class", "lineage-chosen");
      expect(edge("c:11:31")).toHaveAttribute("data-opacity", "1");
      expect(edge("c:12:32")).toHaveAttribute("data-class", "lineage-chosen");
      await user.click(screen.getByRole("button", { name: "id to order_id" }));
      expect(edge("c:11:31")).toHaveAttribute("data-class", "lineage-chosen");
      expect(edge("c:12:32")).toHaveAttribute("data-class", "lineage-off");
      await user.click(screen.getByRole("button", { name: "Close details" }));
      expect(edge("c:11:31")).toHaveAttribute("data-class", "lineage-off");
    });

    test("closing hands the focus to the control used last, also after a press on a line of the canvas", async () => {
      const user = userEvent.setup();
      setup();
      renderPage();
      await drawn();
      await user.click(header("orders"));
      header("order_items").focus();
      await user.keyboard("{Enter}");
      expect(screen.getByRole("region", { name: "Details of order_items" })).toHaveFocus();
      await user.click(edge("c:11:31")!);
      await user.click(screen.getByRole("button", { name: "Close details" }));
      await waitFor(() => expect(header("order_items")).toHaveFocus());
    });

    test("goes when the next answer no longer has it, and does not come back with it", async () => {
      const user = userEvent.setup();
      const shop = shopLineage();
      const near = { ...shop, tables: shop.tables.slice(2), flows: [shop.flows[2]], links: shop.links.slice(6) };
      setup([{ match: /upstream=1/, respond: () => jsonResponse(200, { ...near, focusId: 4 }) }]);
      renderPage("/lineage?focusId=4&upstream=2");
      await drawn();
      header("orders").focus();
      await user.keyboard("{Enter}");
      expect(screen.getByRole("region", { name: "Details of orders" })).toBeInTheDocument();
      screen.getByRole("button", { name: "One step fewer towards the sources" }).click();
      await waitFor(() => expect(screen.queryByRole("region", { name: "Details of orders" })).not.toBeInTheDocument());
      await user.click(screen.getByRole("button", { name: "One more step towards the sources" }));
      await drawn();
      expect(screen.queryByRole("region", { name: "Details of orders" })).not.toBeInTheDocument();
    });

    test("that goes with the keyboard in its panel hands the keyboard back", async () => {
      const shop = shopLineage();
      const near = { ...shop, tables: shop.tables.slice(2), flows: [shop.flows[2]], links: shop.links.slice(6) };
      let release = () => {};
      const held = new Promise<void>((resolve) => (release = resolve));
      setup([
        {
          match: /upstream=1/,
          respond: async () => {
            await held;
            return jsonResponse(200, { ...near, focusId: 4 });
          },
        },
      ]);
      renderPage("/lineage?focusId=4&upstream=2");
      await drawn();
      header("order_totals").focus();
      screen.getByRole("button", { name: "One step fewer towards the sources" }).click();
      // A press that moves no focus, so that the header focused above is the control used last.
      fireEvent.click(header("orders"));
      expect(screen.getByRole("region", { name: "Details of orders" })).toHaveFocus();
      release();
      await waitFor(() => expect(screen.queryByRole("region", { name: "Details of orders" })).not.toBeInTheDocument());
      await waitFor(() => expect(header("order_totals")).toHaveFocus());
    });
  });

  describe("a new answer", () => {
    const columns = (base: number, side: "feeds" | "derivedFrom", ids: number[]) =>
      ids.map((i) => lineageColumn({ id: base + i, name: `c${i}`, [side]: 1 }));
    const pairOf = (order: number[], feeds = 2) =>
      lineage({
        tables: [
          lineageTable({ id: 1, name: "orders", feeds, columns: columns(100, "feeds", order) }),
          lineageTable({ id: 2, name: "result", derivedFrom: 1, columns: columns(200, "derivedFrom", order) }),
        ],
        flows: [{ fromId: 1, toId: 2, tableLinks: 0, columnLinks: order.length }],
        links: order.map((i) => lineageLink(i + 1, 100 + i, 200 + i, { fromTableId: 1, toTableId: 2 })),
      });
    const first = [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11];

    test("that pushes the picked column behind 'more' opens its table again, and one that does not leaves it closed", async () => {
      const user = userEvent.setup();
      // c11 is first at three steps upstream, behind "more" at one, and at the same place at two.
      setup([
        { match: /downstream=4/, respond: () => jsonResponse(200, { ...pairOf(first, 3), focusId: 1 }) },
        { match: /upstream=1&/, respond: () => jsonResponse(200, { ...pairOf(first), focusId: 1 }) },
        { match: /upstream=2&/, respond: () => jsonResponse(200, { ...pairOf([...first].reverse()), focusId: 1 }) },
      ], pairOf([...first].reverse()));
      renderPage("/lineage?focusId=1&columnId=111");
      await drawn();
      expect(row("orders", "c11")).toBeInTheDocument();
      expect(within(box("orders")).getByRole("button", { name: "2 more columns" })).toBeInTheDocument();

      await user.click(screen.getByRole("button", { name: "One step fewer towards the sources" }));
      await user.click(screen.getByRole("button", { name: "One step fewer towards the sources" }));
      await waitFor(() => expect(within(box("orders")).getByRole("button", { name: "Show fewer columns" })).toBeInTheDocument());
      expect(row("orders", "c11")).toBeInTheDocument();

      // Closed by hand, it stays closed through an answer that has the column where it was.
      await user.click(within(box("orders")).getByRole("button", { name: "Show fewer columns" }));
      await user.click(screen.getByRole("button", { name: "One more step towards the results" }));
      await waitFor(() => expect(within(box("orders")).getByText("Results not shown: 2. Show those of orders")).toBeInTheDocument());
      expect(within(box("orders")).getByRole("button", { name: "2 more columns" })).toBeInTheDocument();
    });

    test("that is still loading leaves the empty state of the one on screen, marked busy", async () => {
      const user = userEvent.setup();
      let release = () => {};
      const held = new Promise<void>((resolve) => (release = resolve));
      setup([
        {
          match: "/api/v1/lineage",
          respond: async (url: string) => {
            if (url.includes("databaseId")) await held;
            return jsonResponse(200, lineage());
          },
        },
      ]);
      renderPage();
      const label = await screen.findByText("No lineage in the catalog yet");
      await user.click(screen.getByRole("button", { name: /^Filters/ }));
      await user.click(screen.getByRole("combobox", { name: "Database" }));
      await user.click(await screen.findByRole("option", { name: "shop" }));
      // The database is chosen, and what is said is still about the answer for the whole catalog.
      await waitFor(() => expect(label.closest("[aria-busy]")).toHaveAttribute("aria-busy", "true"));
      expect(screen.getByText("No lineage in the catalog yet")).toBeInTheDocument();
      expect(screen.queryByText("No flow touches this database")).not.toBeInTheDocument();
      release();
      expect(await screen.findByText("No flow touches this database")).toBeInTheDocument();
    });
  });

  test("under a focus, what was left out is to be had by fewer steps", async () => {
    setup([], shopLineage({ truncated: true, total: 900, linksTruncated: true, flows: [{ fromId: 1, toId: 3, tableLinks: 1, columnLinks: 7 }] }));
    const user = userEvent.setup();
    renderPage("/lineage?focusId=3");
    await drawn();
    expect(screen.getByText("Showing 4 of 900 tables. Take fewer steps to see everything within them.")).toBeInTheDocument();
    expect(screen.getByText(/Take fewer steps to see their columns/)).toBeInTheDocument();
    expect(screen.queryByText(/Choose a database/)).not.toBeInTheDocument();
    await user.click(edge("t:1:3")!);
    expect(screen.getByText(/Take fewer steps, or focus on one of the two tables/)).toBeInTheDocument();
  });

  test("lists at most two hundred flows and counts the rest", async () => {
    const user = userEvent.setup();
    const tables = Array.from({ length: 202 }, (_, i) => lineageTable({ id: i + 1, name: `t${i}` }));
    const flows = tables.slice(1).map((table) => ({ fromId: 1, toId: table.id, tableLinks: 1, columnLinks: 0 }));
    setup([], lineage({ tables, flows }));
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Flows shown (201)" }));
    expect(screen.getByText("The first 200 of 201 are listed.")).toBeInTheDocument();
  });

  // axe's `label-content-name-mismatch`: a control whose name is an attribute may show no words that the name does not have.
  test("names by attribute only the controls that show no words", async () => {
    const user = userEvent.setup();
    setup([], shopLineage({ truncated: true }));
    renderPage("/lineage?focusId=3&columnId=33&upstream=0");
    await user.click(await screen.findByRole("button", { name: headerName("order_totals") }));
    await user.click(screen.getByRole("button", { name: "Flows shown (3)" }));
    const named = [...document.querySelectorAll("button[aria-label], a[aria-label], [role='button'][aria-label]")];
    expect(named.length).toBeGreaterThan(0);
    expect(named.filter((control) => !control.getAttribute("aria-label")!.includes(control.textContent!.trim()))).toEqual([]);
  });

  test("reads nothing about suggestions", async () => {
    const user = userEvent.setup();
    const fetchMock = setup();
    renderPage("/lineage?focusId=3&columnId=33");
    await user.click(await screen.findByRole("button", { name: headerName("order_totals") }));
    await user.click(screen.getByRole("button", { name: "Flows shown (3)" }));
    await user.click(screen.getByRole("radio", { name: "Paths" }));
    await user.click(await screen.findByRole("button", { name: /^Steps from shop\.public\.orders / }));
    expect(pathCalls(fetchMock)).toHaveLength(1);
    expect(urls(fetchMock).filter((url) => /suggestion|suggested/.test(url))).toEqual([]);
  });

});

describe("tables opened one by one", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  const shop = shopLineage();
  const report = lineageTable({ id: 5, name: "order_report", tableType: "VIEW", derivedFrom: 1 });
  const withFeeds = (answer: LineageAnswer, tableId: number, more: Partial<LineageAnswer["tables"][number]>): LineageAnswer => ({
    ...answer,
    tables: answer.tables.map((table) => (table.id === tableId ? { ...table, ...more } : table)),
  });
  /** `order_totals` feeds one table more than is shown. */
  const closed = withFeeds(shop, 3, { feeds: 2 });
  /** The same with that table brought. */
  const open: LineageAnswer = { ...closed, tables: [...closed.tables, report], flows: [...closed.flows, { fromId: 3, toId: 5, tableLinks: 1, columnLinks: 0 }] };
  /** Answers with what was opened, as the server does. */
  const serve = (extra: MockRoute[] = []) => setup([...extra, { match: /downstreamOfId=3(&|$)/, respond: answering(open) }], closed);

  const showMark = "Results not shown: 1. Show those of order_totals";
  const hideMark = "Hide the results shown from order_totals";
  const hideButton = "Hide the results shown from here";
  const mark = (table: string, name: string) => within(box(table)).getByRole("button", { name });
  const panelOf = (name: string) => screen.getByRole("region", { name: `Details of ${name}` });
  const chip = () => screen.queryByText(/^Tables opened one by one: /);
  const reportBox = () => document.querySelector('[data-table="order_report"]');

  test("a press on a mark asks for that side of that table, writes it to the address and leaves the steps alone, and a minus takes it back", async () => {
    const user = userEvent.setup();
    const fetchMock = serve();
    renderPage("/lineage?focusId=3");
    await drawn();
    expect(lineageCalls(fetchMock)).toEqual(["/api/v1/lineage?focusId=3&upstream=3&downstream=3"]);
    expect(chip()).not.toBeInTheDocument();
    const press = mark("order_totals", showMark);
    // Not a tab stop: the keyboard opens a side from the panel.
    expect(press).toHaveAttribute("tabindex", "-1");
    expect(press).toHaveTextContent("+1");
    await user.click(press);
    await waitFor(() => expect(reportBox()).toBeInTheDocument());
    expect(lineageCalls(fetchMock).at(-1)).toBe("/api/v1/lineage?focusId=3&upstream=3&downstream=3&downstreamOfId=3");
    expect(address().getAll("downstreamOfId")).toEqual(["3"]);
    expect([address().has("upstreamOfId"), address().has("upstream"), address().has("downstream")]).toEqual([false, false, false]);
    expect(Object.keys(localStorage).filter((key) => key.startsWith("hypatia.viewSettings.lineage.") && !key.endsWith(".filtersOpen"))).toEqual([]);
    expect(screen.getByText("Tables opened one by one: 1")).toBeInTheDocument();
    // A press on the mark opens no panel.
    expect(screen.queryByRole("region", { name: /Details of/ })).not.toBeInTheDocument();

    await user.click(mark("order_totals", hideMark));
    await waitFor(() => expect(reportBox()).not.toBeInTheDocument());
    await waitFor(() => expect(address().has("downstreamOfId")).toBe(false));
    expect(chip()).not.toBeInTheDocument();
    expect(mark("order_totals", showMark)).toBeInTheDocument();
  });

  test("the panel's button shows and hides, keeps the keyboard through both, and the chip hands it to the controls", async () => {
    const user = userEvent.setup();
    serve();
    renderPage("/lineage?focusId=3");
    await drawn();
    await user.click(header("order_totals"));
    const press = within(panelOf("order_totals")).getByRole("button", { name: "Show the other results: 1" });
    expect(within(panelOf("order_totals")).queryByRole("button", { name: /other sources/ })).not.toBeInTheDocument();
    press.focus();
    await user.keyboard("{Enter}");
    await waitFor(() => expect(reportBox()).toBeInTheDocument());
    expect(press).toHaveTextContent(hideButton);
    expect(press).toHaveFocus();
    await user.keyboard("{Enter}");
    await waitFor(() => expect(reportBox()).not.toBeInTheDocument());
    await waitFor(() => expect(press).toHaveTextContent("Show the other results: 1"));
    expect(press).toHaveFocus();

    await user.keyboard("{Enter}");
    await waitFor(() => expect(reportBox()).toBeInTheDocument());
    await user.click(screen.getByRole("button", { name: "Hide everything opened one by one" }));
    await waitFor(() => expect(reportBox()).not.toBeInTheDocument());
    expect(address().has("downstreamOfId")).toBe(false);
    expect(chip()).not.toBeInTheDocument();
    expect(document.activeElement).toBe(controls());
  });

  test("a hiding that leaves nothing to show on that side hands the keyboard to the panel", async () => {
    const user = userEvent.setup();
    setup([], shop);
    renderPage("/lineage?focusId=3&downstreamOfId=3");
    await drawn();
    await user.click(header("order_totals"));
    const press = within(panelOf("order_totals")).getByRole("button", { name: hideButton });
    await user.click(press);
    await waitFor(() => expect(press).not.toBeInTheDocument());
    expect(panelOf("order_totals")).toHaveFocus();
    expect(address().has("downstreamOfId")).toBe(false);
  });

  test("a press turns the mark at once, also while the picture of before is still on screen", async () => {
    const user = userEvent.setup();
    let release = () => {};
    let held = new Promise<void>((resolve) => (release = resolve));
    serve([
      {
        match: /downstreamOfId=3(&|$)/,
        respond: async (url: string) => {
          await held;
          return answering(open)(url);
        },
      },
    ]);
    renderPage("/lineage?focusId=3");
    await drawn();
    await user.click(mark("order_totals", showMark));
    expect(mark("order_totals", hideMark)).toHaveTextContent("−");
    expect(screen.getByText("Tables opened one by one: 1")).toBeInTheDocument();
    expect(box("orders").closest("[aria-busy]")).toHaveAttribute("aria-busy", "true");
    release();
    await waitFor(() => expect(reportBox()).toBeInTheDocument());
    held = Promise.resolve();
  });

  test("a hidden side keeps its minus until the answer says how much is hidden", async () => {
    const user = userEvent.setup();
    let release = () => {};
    const held = new Promise<void>((resolve) => (release = resolve));
    // Opened by the address, so that the picture without it has never been asked for.
    const fetchMock = serve([
      {
        match: /downstream=3$/,
        respond: async (url: string) => {
          await held;
          return answering(closed)(url);
        },
      },
    ]);
    renderPage("/lineage?focusId=3&downstreamOfId=3");
    await drawn();
    await user.click(header("order_totals"));
    const press = within(panelOf("order_totals")).getByRole("button", { name: hideButton });
    await user.click(press);
    await waitFor(() => expect(lineageCalls(fetchMock)).toHaveLength(2));
    expect(press).toBeInTheDocument();
    expect(press).toHaveFocus();
    expect(mark("order_totals", hideMark)).toBeInTheDocument();
    // A second press meanwhile has nothing to do.
    await user.click(press);
    expect(address().has("downstreamOfId")).toBe(false);
    release();
    await waitFor(() => expect(press).toHaveTextContent("Show the other results: 1"));
    expect(press).toHaveFocus();
  });

  test("another focus, or none, starts with nothing opened", async () => {
    const user = userEvent.setup();
    const fetchMock = serve();
    renderPage("/lineage?focusId=3&downstreamOfId=3");
    await drawn();
    await user.click(screen.getByRole("button", { name: entryName("orders") }));
    await waitFor(() => expect(asked(fetchMock).get("focusId")).toBe("1"));
    expect(address().has("downstreamOfId")).toBe(false);
    expect(asked(fetchMock).has("downstreamOfId")).toBe(false);

    await user.click(await waitFor(() => mark("order_totals", showMark)));
    await waitFor(() => expect(address().getAll("downstreamOfId")).toEqual(["3"]));
    await user.click(screen.getByRole("button", { name: "Clear focus" }));
    await waitFor(() => expect(address().has("focusId")).toBe(false));
    expect(address().has("downstreamOfId")).toBe(false);
    // Without a focus a mark is a number and no button.
    await waitFor(() => expect(within(box("order_totals")).queryByRole("button", { name: /shown/ })).not.toBeInTheDocument());
  });

  test("the panel's focus button starts with nothing opened", async () => {
    const user = userEvent.setup();
    const fetchMock = serve();
    renderPage("/lineage?focusId=3&downstreamOfId=3");
    await drawn();
    await user.click(header("orders"));
    await user.click(within(panelOf("orders")).getByRole("button", { name: "Focus here" }));
    await waitFor(() => expect(asked(fetchMock).get("focusId")).toBe("1"));
    expect(address().has("downstreamOfId")).toBe(false);
  });

  test("a focus that names a column opens around its table", async () => {
    const user = userEvent.setup();
    // The address says a column; the answer says the table it is of.
    setup([{ match: /focusId=33&/, respond: () => jsonResponse(200, { ...closed, focusId: 3 }) }], closed);
    renderPage("/lineage?focusId=33");
    await drawn();
    await user.click(mark("order_totals", showMark));
    await waitFor(() => expect(address().getAll("downstreamOfId")).toEqual(["3"]));
    expect(address().get("focusId")).toBe("33");
  });

  test("a press on the picture of another focus, kept while the next one loads, opens nothing", async () => {
    const user = userEvent.setup();
    let release = () => {};
    const held = new Promise<void>((resolve) => (release = resolve));
    serve([
      {
        match: /focusId=1&/,
        respond: async (url: string) => {
          await held;
          return answering(closed)(url);
        },
      },
    ]);
    renderPage("/lineage?focusId=3");
    await drawn();
    await user.click(screen.getByRole("button", { name: entryName("orders") }));
    await user.click(mark("order_totals", showMark));
    expect(address().has("downstreamOfId")).toBe(false);
    release();
  });

  test("a path that leaves the picture at a table that can be opened offers that table's sources and results", async () => {
    const user = userEvent.setup();
    const fetchMock = setup([], cut());
    renderPage("/lineage?focusId=3&columnId=33");
    await drawn();
    const status = screen.getByText(/The path of order_totals.items_total is lit/).closest('[role="status"]')!;
    expect(status).toHaveTextContent("beyond what is shown (links not shown: 2)");
    expect(status).toHaveTextContent("beyond what is shown (links not shown: 3)");
    // In place of one more step for the whole side.
    expect(screen.queryByRole("button", { name: /one step further/ })).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /to follow it/ })).not.toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Follow the path: show the sources of order_totals" }));
    await waitFor(() => expect(asked(fetchMock).getAll("upstreamOfId")).toEqual(["3"]));
    expect([address().get("upstream"), address().get("downstream")]).toEqual([null, null]);
    // The button that went leaves the keyboard on the controls above the picture.
    expect(document.activeElement).toBe(controls());
    await user.click(await screen.findByRole("button", { name: "Follow the path: show the results of order_totals" }));
    await waitFor(() => expect(asked(fetchMock).getAll("downstreamOfId")).toEqual(["3"]));
    // Both sides are open and the path still goes on beyond: what is left is the whole side.
    expect(await screen.findByRole("button", { name: "Follow the path one step further towards the sources" })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /^Follow the path: / })).not.toBeInTheDocument();
  });

  test("offers nothing of a side that was just opened while the answer is on its way", async () => {
    const user = userEvent.setup();
    let release = () => {};
    const held = new Promise<void>((resolve) => (release = resolve));
    setup(
      [
        {
          match: /upstreamOfId/,
          respond: async () => {
            await held;
            return jsonResponse(200, { ...cut(), focusId: 3 });
          },
        },
      ],
      cut(),
    );
    renderPage("/lineage?focusId=3&columnId=33");
    await drawn();
    await user.click(screen.getByRole("button", { name: "Follow the path: show the sources of order_totals" }));
    expect(screen.queryByRole("button", { name: "Follow the path one step further towards the sources" })).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /to follow it/ })).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Follow the path: show the results of order_totals" })).toBeInTheDocument();
    release();
    expect(await screen.findByRole("button", { name: "Follow the path one step further towards the sources" })).toBeInTheDocument();
  });

  test("a path that leaves the picture at a table beside the focus offers to show that table's sources", async () => {
    const user = userEvent.setup();
    const fetchMock = setup([], beside());
    renderPage("/lineage?focusId=1&columnId=33");
    await drawn();
    expect(screen.queryByRole("button", { name: /to follow it/ })).not.toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Follow the path: show the sources of order_items" }));
    await waitFor(() => expect(asked(fetchMock).getAll("upstreamOfId")).toEqual(["2"]));
    expect(asked(fetchMock).get("focusId")).toBe("1");
  });

  test("an address that opens tables with no focus is cleaned, and says so", async () => {
    const fetchMock = serve();
    renderPage("/lineage?upstreamOfId=1&downstreamOfId=3");
    await drawn();
    expect(screen.getByRole("note")).toHaveTextContent("Part of the link you opened no longer applies");
    await waitFor(() => expect(address().toString()).toBe(""));
    expect(lineageCalls(fetchMock)).toEqual(["/api/v1/lineage?"]);
  });

  test("an address with more than ten tables on a side is left out with the note", async () => {
    const fetchMock = serve();
    renderPage(`/lineage?focusId=3&${Array.from({ length: 11 }, (_, i) => `downstreamOfId=${i + 1}`).join("&")}`);
    await drawn();
    expect(screen.getByRole("note")).toBeInTheDocument();
    expect(address().has("downstreamOfId")).toBe(false);
    expect(asked(fetchMock).has("downstreamOfId")).toBe(false);
  });

  test("a cut answer has a number on the box, and in the panel a button that says why it is off", async () => {
    const user = userEvent.setup();
    setup([], { ...closed, truncated: true, total: 900 });
    renderPage("/lineage?focusId=3");
    await drawn();
    expect(within(box("order_totals")).getByText("Results not shown: 1")).toBeInTheDocument();
    expect(within(box("order_totals")).queryByRole("button", { name: /shown/ })).not.toBeInTheDocument();
    await user.click(header("order_totals"));
    const press = within(panelOf("order_totals")).getByRole("button", { name: "Show the other results: 1" });
    expect(press).toHaveAttribute("aria-disabled", "true");
    expect(press).toHaveAccessibleDescription(
      "The picture is cut at its limit, so nothing more can be shown. Take fewer steps or hide tables you opened.",
    );
    await user.click(press);
    expect(address().has("downstreamOfId")).toBe(false);
  });

  test("ten tables of a side is the most, and the panel says so", async () => {
    const user = userEvent.setup();
    const tables = Array.from({ length: 12 }, (_, i) => lineageTable({ id: i + 1, name: `t${i + 1}`, feeds: 1 }));
    setup([], lineage({ tables }));
    const ten = Array.from({ length: 10 }, (_, i) => `downstreamOfId=${i + 1}`).join("&");
    renderPage(`/lineage?focusId=1&${ten}`);
    await screen.findByRole("button", { name: headerName("t12") });
    expect(screen.getByText("Tables opened one by one: 10")).toBeInTheDocument();
    expect(within(box("t12")).getByText("Results not shown: 1")).toBeInTheDocument();
    expect(within(box("t12")).queryByRole("button", { name: /shown/ })).not.toBeInTheDocument();
    await user.click(header("t12"));
    const press = within(panelOf("t12")).getByRole("button", { name: "Show the other results: 1" });
    expect(press).toHaveAttribute("aria-disabled", "true");
    expect(press).toHaveAccessibleDescription(
      "At most 10 tables can be opened one by one on each side. Hide one, or take one more step for the whole side.",
    );
  });

  const many = Array.from({ length: 12 }, (_, i) => lineageTable({ id: i + 1, name: `t${i + 1}`, feeds: 1 }));
  /** `t12` is a source of the focus `t1` with a result of its own, which no step towards the focus's results reaches. */
  const aside = lineage({
    tables: many.map((table) => {
      if (table.id === 1) return { ...table, derivedFrom: 1, feeds: 0 };
      return table.id === 12 ? { ...table, feeds: 2 } : table;
    }),
    flows: [{ fromId: 12, toId: 1, tableLinks: 1, columnLinks: 0 }],
  });

  test.each([
    // The focus itself has a result that is not shown, so that only the number of steps is in the way.
    ["at its last step", "&downstream=10", lineage({ tables: many })],
    ["with nothing further", "", aside],
  ])("a side %s is not advised a step", async (_why, steps, answer) => {
    const user = userEvent.setup();
    setup([], answer);
    const ten = Array.from({ length: 10 }, (_, i) => `downstreamOfId=${i + 2}`).join("&");
    renderPage(`/lineage?focusId=1&${ten}${steps}`);
    await user.click(await screen.findByRole("button", { name: headerName("t12") }));
    expect(within(panelOf("t12")).getByRole("button", { name: "Show the other results: 1" })).toHaveAccessibleDescription(
      "At most 10 tables can be opened one by one on each side. Hide one to open another.",
    );
  });

  test("one table opened on both sides is one table", async () => {
    setup([], withFeeds(closed, 3, { derivedFrom: 3 }));
    renderPage("/lineage?focusId=3&upstreamOfId=3&downstreamOfId=3");
    await drawn();
    expect(screen.getByText("Tables opened one by one: 1")).toBeInTheDocument();
  });

  // 2: a failed answer
  test.each(["mark", "panel"])("a press from a %s whose answer fails keeps the chip as the way back, and the keyboard on the page", async (from) => {
    const user = userEvent.setup();
    setup([{ match: /downstreamOfId/, respond: () => jsonResponse(500, {}) }], closed);
    renderPage("/lineage?focusId=3");
    await drawn();
    if (from === "mark") {
      await user.click(mark("order_totals", showMark));
    } else {
      await user.click(header("order_totals"));
      within(panelOf("order_totals")).getByRole("button", { name: "Show the other results: 1" }).focus();
      await user.keyboard("{Enter}");
    }
    expect(await screen.findByText("The lineage could not be loaded")).toBeInTheDocument();
    expect(screen.queryByTestId("flow")).not.toBeInTheDocument();
    expect(screen.getByText("Tables opened one by one: 1")).toBeInTheDocument();
    await waitFor(() => expect(document.activeElement).toBe(controls()));

    await user.click(screen.getByRole("button", { name: "Hide everything opened one by one" }));
    await drawn();
    expect(address().has("downstreamOfId")).toBe(false);
    expect(chip()).not.toBeInTheDocument();
    // A panel that was open comes back with the picture and takes the keyboard, as it does when it opens.
    expect(document.activeElement).toBe(from === "mark" ? controls() : panelOf("order_totals"));
  });

  test("a page that opens to a failed answer keeps the keyboard where it is, with the chip", async () => {
    setup([{ match: "/api/v1/lineage", respond: () => jsonResponse(500, {}) }]);
    renderPage("/lineage?focusId=3&upstreamOfId=1&downstreamOfId=1&downstreamOfId=3");
    expect(await screen.findByText("The lineage could not be loaded")).toBeInTheDocument();
    // Each id once, whichever list names it.
    expect(screen.getByText("Tables opened one by one: 2")).toBeInTheDocument();
    expect(document.activeElement).toBe(document.body);
  });

  test("an id that is no table of the picture is not counted, and goes at the next opening", async () => {
    const user = userEvent.setup();
    serve();
    renderPage("/lineage?focusId=3&upstreamOfId=99");
    await drawn();
    expect(chip()).not.toBeInTheDocument();
    await user.click(mark("order_totals", showMark));
    await waitFor(() => expect(address().getAll("downstreamOfId")).toEqual(["3"]));
    expect(address().has("upstreamOfId")).toBe(false);
  });

  test("what is said of a picture that is too large names the opened tables too", async () => {
    const hidden = "Hiding the tables you opened one by one helps too.";
    setup([], { ...open, truncated: true, total: 900, linksTruncated: true });
    renderPage("/lineage?focusId=3&downstreamOfId=3");
    await drawn();
    expect(screen.getByText(`Showing 5 of 900 tables. Take fewer steps to see everything within them. ${hidden}`)).toBeInTheDocument();
    expect(screen.getByText(new RegExp(`Take fewer steps to see their columns\\. ${hidden}$`))).toBeInTheDocument();
  });

  test("boxes without columns and a layout that cannot be made name them too", async () => {
    const user = userEvent.setup();
    FakeWorker.reset();
    vi.stubGlobal("Worker", FakeWorker);
    const tables = Array.from({ length: 301 }, (_, i) => lineageTable({ id: i + 1, name: `t${i}`, feeds: 1 }));
    setup([], lineage({ tables }));
    renderPage("/lineage?focusId=1&downstreamOfId=2");
    const gate = await screen.findByRole("region", { name: "Large graph" });
    expect(screen.getByText(/columns are not drawn\. Take fewer steps to see the columns\. Hiding the tables/)).toBeInTheDocument();
    await user.click(within(gate).getByRole("button", { name: "Show everything" }));
    await waitFor(() => expect(FakeWorker.instances.at(-1)?.posted).toHaveLength(1));
    const worker = FakeWorker.instances.at(-1)!;
    act(() => worker.reply({ id: worker.posted[0]!.id, error: "boom" }));
    expect(
      screen.getByText("These flows are too many to lay out together. Take fewer steps. Hiding the tables you opened one by one helps too."),
    ).toBeInTheDocument();
  });

  describe("the view after a press", () => {
    /** happy-dom measures nothing: the canvas is as wide as `width`, and the floating panel 280 px. */
    const canvasOf = (width: number) => {
      vi.spyOn(HTMLElement.prototype, "clientWidth", "get").mockReturnValue(width);
      vi.spyOn(HTMLElement.prototype, "clientHeight", "get").mockReturnValue(5000);
      vi.spyOn(HTMLElement.prototype, "offsetWidth", "get").mockImplementation(function (this: HTMLElement) {
        return this.hasAttribute("data-lineage-panel") ? 280 : 0;
      });
      fitBoundsCalls.length = 0;
      fitBoundsViews.length = 0;
      setViewportCalls.length = 0;
      Object.assign(stubViewport, { x: 0, y: 0, zoom: 1 });
    };
    const at = (id: number) => {
      const node = screen.getByTestId(`node:${id}`);
      return { x: Number(node.dataset.x), y: Number(node.dataset.y) };
    };
    const lastFit = () => fitBoundsViews.at(-1)!;
    /** The fit of every frame, as for a first answer. */
    const WHOLE = { padding: "24px" };

    /** A source of `orders` that is not shown: bringing it moves every other table one rank to the right. */
    const fed = withFeeds(shop, 1, { derivedFrom: 1 });
    const raw = lineageTable({ id: 6, name: "raw_orders", feeds: 1 });
    const unfed: LineageAnswer = { ...fed, tables: [...fed.tables, raw], flows: [...fed.flows, { fromId: 6, toId: 1, tableLinks: 1, columnLinks: 0 }] };
    const sourceMark = "Sources not shown: 1. Show those of orders";

    test("holds the pressed table where it was on the screen, at the same zoom", async () => {
      const user = userEvent.setup();
      canvasOf(5000);
      // Half size, and far enough from the edges that what is added on the left is in sight.
      Object.assign(stubViewport, { x: 1000, y: 800, zoom: 0.5 });
      setup([{ match: /upstreamOfId=1(&|$)/, respond: answering(unfed) }], fed);
      renderPage("/lineage?focusId=3");
      await drawn();
      await waitFor(() => expect(fitBoundsViews).toHaveLength(1));
      expect(lastFit().options).toEqual(WHOLE);
      // The frame of the one database, around the four boxes.
      expect(lastFit().bounds.x).toBe(Math.min(...[1, 2, 3, 4].map((id) => at(id).x)) - 16);
      const was = at(1);
      await user.click(mark("orders", sourceMark));
      await waitFor(() => expect(setViewportCalls).toHaveLength(1));
      const now = at(1);
      expect(now.x).toBeGreaterThan(was.x);
      expect(setViewportCalls[0]).toEqual({ x: 1000 - (now.x - was.x) * 0.5, y: 800 - (now.y - was.y) * 0.5, zoom: 0.5 });
      expect(fitBoundsViews).toHaveLength(1);
    });

    test.each([
      ["closed", false],
      ["open", true],
    ])("treats what the panel covers as out of sight: the panel %s", async (_how, open) => {
      const user = userEvent.setup();
      canvasOf(5000);
      // Low enough that nothing is above the view.
      stubViewport.y = 1000;
      // Just wide enough for the table that is added, with less to spare than the panel takes.
      vi.spyOn(HTMLElement.prototype, "clientWidth", "get").mockImplementation(() =>
        document.querySelector('[data-testid="node:5"]') ? at(5).x + LINEAGE_NODE_WIDTH + 10 : 5000,
      );
      serve();
      renderPage("/lineage?focusId=3");
      await drawn();
      if (open) {
        await user.click(header("order_totals"));
        await user.click(within(panelOf("order_totals")).getByRole("button", { name: "Show the other results: 1" }));
        await waitFor(() => expect(fitBoundsCalls.at(-1)).toContain("5"));
        // The panel's 280 px and the 12 px beside it.
        expect(lastFit().options).toEqual({ padding: { right: "292px" } });
        expect(lastFit().bounds.x + lastFit().bounds.width).toBeGreaterThanOrEqual(at(5).x + LINEAGE_NODE_WIDTH);
        expect(setViewportCalls).toEqual([]);
      } else {
        await user.click(mark("order_totals", showMark));
        await waitFor(() => expect(setViewportCalls).toHaveLength(1));
        expect(fitBoundsViews).toHaveLength(1);
      }
    });

    test("does not count a panel that covers more than half of the canvas", async () => {
      const user = userEvent.setup();
      canvasOf(500);
      serve();
      renderPage("/lineage?focusId=3");
      await drawn();
      await user.click(header("order_totals"));
      await user.click(within(panelOf("order_totals")).getByRole("button", { name: "Show the other results: 1" }));
      await waitFor(() => expect(fitBoundsCalls.at(-1)).toContain("5"));
      expect(lastFit().options).toEqual({ padding: { right: "0px" } });
    });

    test("is the whole picture for a step, for another focus and for the chip", async () => {
      const user = userEvent.setup();
      canvasOf(5000);
      serve();
      renderPage("/lineage?focusId=3");
      await drawn();
      await user.click(mark("order_totals", showMark));
      await waitFor(() => expect(setViewportCalls).toHaveLength(1));
      for (const press of ["One step fewer towards the sources", "Hide everything opened one by one"]) {
        const before = fitBoundsViews.length;
        await user.click(screen.getByRole("button", { name: press }));
        await waitFor(() => expect(fitBoundsViews).toHaveLength(before + 1));
        expect(lastFit().options).toEqual(WHOLE);
      }
      const before = fitBoundsViews.length;
      await user.click(screen.getByRole("button", { name: entryName("orders") }));
      await waitFor(() => expect(fitBoundsViews).toHaveLength(before + 1));
      expect(lastFit().options).toEqual(WHOLE);
      expect(setViewportCalls).toHaveLength(1);
    });

    test.each([
      ["a step", "One step fewer towards the sources"],
      ["another focus", entryName("orders")],
    ])("is the whole picture for %s taken while a press is still unanswered", async (_what, control) => {
      const user = userEvent.setup();
      canvasOf(5000);
      const never = new Promise<never>(() => {});
      serve([{ match: /focusId=3&upstream=3&downstream=3&downstreamOfId=3$/, respond: () => never }]);
      renderPage("/lineage?focusId=3");
      await drawn();
      await waitFor(() => expect(fitBoundsViews).toHaveLength(1));
      await user.click(mark("order_totals", showMark));
      await user.click(screen.getByRole("button", { name: control }));
      await waitFor(() => expect(fitBoundsViews).toHaveLength(2));
      expect(lastFit().options).toEqual(WHOLE);
      expect(setViewportCalls).toEqual([]);
    });

    test("is not held by a press that was taken back before its answer came", async () => {
      const user = userEvent.setup();
      canvasOf(5000);
      const never = new Promise<never>(() => {});
      let imported = false;
      // It brings a table: an answer that moved nothing would leave the view alone.
      const later = open;
      setup(
        [
          { match: /downstreamOfId/, respond: () => never },
          { match: "/api/v1/lineage", respond: (url) => answering(imported ? later : closed)(url) },
        ],
        closed,
      );
      const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
      renderWithProviders(<Lineage />, { route: "/lineage?focusId=3", queryClient });
      await drawn();
      await waitFor(() => expect(fitBoundsViews).toHaveLength(1));
      await user.click(mark("order_totals", showMark));
      await user.click(mark("order_totals", hideMark));
      // The picture is that of before, so nothing was laid out or looked at again.
      expect(fitBoundsViews).toHaveLength(1);
      // An import, say, much later.
      imported = true;
      await act(() => queryClient.invalidateQueries({ queryKey: ["graph"] }));
      await waitFor(() => expect(fitBoundsViews).toHaveLength(2));
      expect(lastFit().options).toEqual(WHOLE);
      expect(setViewportCalls).toEqual([]);
    });

    test("is left alone when the same question is answered again with every box where it was", async () => {
      const user = userEvent.setup();
      canvasOf(5000);
      let answer = closed;
      setup([{ match: "/api/v1/lineage", respond: (url) => answering(answer)(url) }], closed);
      const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
      renderWithProviders(<Lineage />, { route: "/lineage?focusId=3&colorBy=classification&colorClassification=gdpr", queryClient });
      await drawn();
      await waitFor(() => expect(fitBoundsViews).toHaveLength(1));
      // A mark put on a column: the answer differs in its classifications alone.
      answer = { ...closed, classifications: [{ classification: classificationRef(), tableIds: [], columnIds: [33], toCheck: [], exempt: [] }] };
      await act(() => queryClient.invalidateQueries({ queryKey: ["graph"] }));
      await waitFor(() => expect(row("order_totals", "items_total")).toHaveAttribute("data-mark", "carries"));
      expect(fitBoundsViews).toHaveLength(1);
      expect(setViewportCalls).toEqual([]);
      // Another question with the same boxes is another picture, and is looked at whole.
      await user.click(screen.getByRole("button", { name: "One step fewer towards the sources" }));
      await waitFor(() => expect(fitBoundsViews).toHaveLength(2));
      expect(lastFit().options).toEqual(WHOLE);
      expect(setViewportCalls).toEqual([]);
    });
  });

  // The marks of an opened table are the same whatever colours the picture.
  test.each(["none", "transformation", "owner", "classification"])("an opened table keeps its marks with the colouring %s", async (colorBy) => {
    const user = userEvent.setup();
    const coloured: LineageAnswer = {
      ...withFeeds(open, 3, { derivedFrom: 3 }),
      owners: [{ owner: ownerRef(), tableIds: [3] }],
      classifications: [{ classification: classificationRef(), tableIds: [3], columnIds: [], toCheck: [{ fromId: 32, toId: 41 }], exempt: [] }],
    };
    setup([], coloured);
    const classification = colorBy === "classification" ? "&colorClassification=gdpr" : "";
    renderPage(`/lineage?focusId=3&downstreamOfId=3&colorBy=${colorBy}${classification}`);
    await waitFor(() => expect(box("order_totals")).toBeInTheDocument());
    expect(mark("order_totals", hideMark)).toHaveTextContent("−");
    expect(mark("order_totals", "Sources not shown: 1. Show those of order_totals")).toHaveTextContent("+1");
    expect(box("order_totals").getAttribute("data-owner")).toBe(colorBy === "owner" ? "payments" : null);
    expect(box("order_totals").getAttribute("data-mark")).toBe(colorBy === "classification" ? "carries" : null);
    await user.click(mark("order_totals", "Sources not shown: 1. Show those of order_totals"));
    expect(address().getAll("upstreamOfId")).toEqual(["3"]);
    expect(address().get("colorBy")).toBe(colorBy === "none" ? null : colorBy);
  });
});

describe("the colouring of the picture", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  const owned = shopLineage({ owners: [{ owner: ownerRef(), tableIds: [1] }] });
  const choose = async (user: ReturnType<typeof userEvent.setup>, name: string) => {
    await user.click(screen.getByRole("combobox", { name: "Colouring" }));
    await user.click(await screen.findByRole("option", { name }));
  };

  test("is written to the address and read from it, with one request that never says it", async () => {
    const user = userEvent.setup();
    const fetchMock = setup([], owned);
    renderPage();
    await drawn();
    await choose(user, "What happens to the data");
    expect(address().get("colorBy")).toBe("transformation");
    expect(edge("c:11:31")).toHaveAttribute("data-class", "lineage-t-copy");
    expect(edge("c:22:33")).toHaveAttribute("data-class", "lineage-t-aggregated");
    expect(screen.getByText("Copied as is")).toBeInTheDocument();
    await choose(user, "Owner");
    expect(address().get("colorBy")).toBe("owner");
    expect(box("orders")).toHaveAttribute("data-owner", "payments");
    expect(box("order_items")).toHaveAttribute("data-owner", "");
    expect(within(box("order_items")).getByRole("button", { name: /^order_items / })).toHaveAccessibleName(
      "order_items No owner · shop.public Sources: 0, results: 1.",
    );
    expect(within(box("orders")).getByRole("button", { name: /^orders / })).toHaveAccessibleName(
      "orders Payments squad · shop.public Sources: 0, results: 1.",
    );
    expect(screen.getByText("Payments squad, tables: 1")).toBeInTheDocument();
    await choose(user, "No colouring");
    expect(address().has("colorBy")).toBe(false);
    expect(box("orders")).not.toHaveAttribute("data-owner");
    expect(lineageCalls(fetchMock)).toEqual(["/api/v1/lineage?"]);
  });

  test("comes from the address alone", async () => {
    const fetchMock = setup([], owned);
    renderPage("/lineage?colorBy=transformation");
    await waitFor(() => expect(box("orders")).toBeInTheDocument());
    expect(screen.getByRole("combobox", { name: "Colouring" })).toHaveValue("What happens to the data");
    expect(edge("c:11:31")).toHaveAttribute("data-class", "lineage-t-copy");
    expect(lineageCalls(fetchMock)).toEqual(["/api/v1/lineage?"]);
  });

  test("that is not one is left out with the note", async () => {
    setup();
    renderPage("/lineage?colorBy=rainbow");
    await drawn();
    expect(screen.getByRole("note")).toHaveTextContent("Part of the link you opened no longer applies");
    expect(address().has("colorBy")).toBe(false);
  });

  test("asks for no new layout, whatever is chosen", async () => {
    const user = userEvent.setup();
    FakeWorker.reset();
    vi.stubGlobal("Worker", FakeWorker);
    const marked = { classification: classificationRef(), tableIds: [], columnIds: [12], toCheck: [{ fromId: 12, toId: 32 }], exempt: [] };
    setup([], shopLineage({ ...owned, classifications: [marked] }));
    renderPage();
    const posted = () => FakeWorker.instances.flatMap((worker) => worker.posted);
    await waitFor(() => expect(posted()).toHaveLength(1));
    act(() => FakeWorker.instances[0]!.answer());
    await drawn();
    await choose(user, "What happens to the data");
    expect(edge("c:11:31")).toHaveAttribute("data-class", "lineage-t-copy");
    await choose(user, "Owner");
    expect(box("orders")).toHaveAttribute("data-owner", "payments");
    await choose(user, "GDPR, to check: 1");
    expect(edge("c:12:32")).toHaveAttribute("data-class", "lineage-check");
    expect(posted()).toHaveLength(1);
  });

  test("colours the picture that is drawn while the next one is laid out", async () => {
    const user = userEvent.setup();
    FakeWorker.reset();
    vi.stubGlobal("Worker", FakeWorker);
    const search = ownerRef({ id: 4, key: "search", name: "Search team" });
    const focused = shopLineage({ focusId: 4, owners: [{ owner: search, tableIds: [1] }] });
    // Around a focus another team answers for `orders`, so that the two answers cannot be taken for one another.
    setup([{ match: "/api/v1/lineage", respond: (url) => jsonResponse(200, url.includes("focusId") ? focused : owned) }], owned);
    renderPage("/lineage?colorBy=owner");
    const posted = () => FakeWorker.instances.flatMap((worker) => worker.posted);
    await waitFor(() => expect(posted()).toHaveLength(1));
    act(() => FakeWorker.instances[0]!.answer());
    await waitFor(() => expect(box("orders")).toHaveAttribute("data-owner", "payments"));
    await user.click(screen.getByRole("button", { name: entryName("customer_totals") }));
    await waitFor(() => expect(posted()).toHaveLength(2));
    // The legend is of the answer that has arrived; the boxes still on screen are of the one before.
    expect(screen.getByText("Search team, tables: 1")).toBeInTheDocument();
    expect(box("orders")).toHaveAttribute("data-owner", "payments");
    act(() => FakeWorker.instances.at(-1)!.answer());
    await waitFor(() => expect(box("orders")).toHaveAttribute("data-owner", "search"));
  });

  test("is not offered over the list of paths, and stays in the address for the picture", async () => {
    const user = userEvent.setup();
    setup([], owned);
    renderPage("/lineage?colorBy=owner");
    await screen.findByRole("list", { name: "Legend" });
    await user.click(screen.getByRole("radio", { name: "Paths" }));
    expect(screen.queryByRole("combobox", { name: "Colouring" })).not.toBeInTheDocument();
    expect(screen.queryByRole("list", { name: "Legend" })).not.toBeInTheDocument();
    expect(address().get("colorBy")).toBe("owner");
    await user.click(screen.getByRole("radio", { name: "Picture" }));
    expect(screen.getByRole("combobox", { name: "Colouring" })).toHaveValue("Owner");
    await waitFor(() => expect(box("orders")).toHaveAttribute("data-owner", "payments"));
  });
});

/** The small shop with one result to check for GDPR, and the address that draws it. */
const classified = shopLineage({
  classifications: [{ classification: classificationRef(), tableIds: [], columnIds: [12, 22], toCheck: [{ fromId: 12, toId: 32 }], exempt: [] }],
});
const asking = "/lineage?colorBy=classification&colorClassification=gdpr";
const loaded = () => waitFor(() => expect(box("orders")).toBeInTheDocument());

describe("the colouring by a classification", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  test("an option writes both parameters, and another colouring takes the key away", async () => {
    const user = userEvent.setup();
    const fetchMock = setup([], classified);
    renderPage();
    await drawn();
    await user.click(screen.getByRole("combobox", { name: "Colouring" }));
    await user.click(await screen.findByRole("option", { name: "GDPR, to check: 1" }));
    expect(address().get("colorBy")).toBe("classification");
    expect(address().get("colorClassification")).toBe("gdpr");
    expect(edge("c:12:32")).toHaveAttribute("data-class", "lineage-check");
    expect(edge("c:12:32")).toHaveTextContent("!");
    expect(edge("c:22:33")).toHaveAttribute("data-class", "lineage-carries");
    expect(row("orders", "customer_id")).toHaveAttribute("data-mark", "carries");
    expect(row("orders", "customer_id")).toHaveAccessibleName("customer_id bigint Marked GDPR");
    expect(row("order_totals", "customer_id")).toHaveAttribute("data-mark", "check");
    expect(row("order_totals", "customer_id")).toHaveAccessibleName(
      "customer_id bigint Not marked GDPR, though made from data that is",
    );
    expect(row("order_totals", "items_total")).not.toHaveAttribute("data-mark");
    expect(row("customer_totals", "customer_id")).not.toHaveAttribute("data-mark");
    expect(within(box("order_totals")).getByRole("button", { name: /^order_totals / })).toHaveAccessibleName(
      "order_totals shop.public Sources: 2, results: 1. Columns to check: 1.",
    );
    expect(within(box("orders")).getByRole("button", { name: /^orders / })).toHaveAccessibleName(
      "orders shop.public Sources: 0, results: 1. Columns marked (1): GDPR.",
    );
    await user.click(screen.getByRole("combobox", { name: "Colouring" }));
    await user.click(await screen.findByRole("option", { name: "Owner" }));
    expect(address().get("colorBy")).toBe("owner");
    expect(address().has("colorClassification")).toBe(false);
    expect(screen.queryByRole("button", { name: /^Results to check/ })).not.toBeInTheDocument();
    expect(lineageCalls(fetchMock)).toEqual(["/api/v1/lineage?"]);
  });

  test("a key the answer lacks stays in the address and marks nothing", async () => {
    setup([], classified);
    renderPage("/lineage?colorBy=classification&colorClassification=secret");
    await loaded();
    expect(address().get("colorClassification")).toBe("secret");
    expect(screen.getByText("Nothing shown here carries secret.")).toBeInTheDocument();
    expect(document.querySelector("[data-mark]")).toBeNull();
    expect(screen.queryByRole("button", { name: /^Results to check/ })).not.toBeInTheDocument();
    expect(screen.queryByRole("note")).not.toBeInTheDocument();
  });

  test("a value that cannot be a key is left out with the note", async () => {
    setup([], classified);
    renderPage("/lineage?colorBy=classification&colorClassification=Not%20a%20key");
    await loaded();
    expect(screen.getByRole("note")).toHaveTextContent("Part of the link you opened no longer applies");
    expect(address().has("colorClassification")).toBe(false);
    expect(screen.getByRole("combobox", { name: "Colouring" })).toHaveValue("No colouring");
  });

  test("by classification without a key is no colouring", async () => {
    setup([], classified);
    renderPage("/lineage?colorBy=classification");
    await loaded();
    expect(screen.getByRole("combobox", { name: "Colouring" })).toHaveValue("No colouring");
    expect(edge("c:12:32")).toHaveAttribute("data-class", "");
    expect(edge("c:12:32")).toHaveAttribute("data-dash", "8 4");
  });

  test("says when the answer carries too many marks, and draws none", async () => {
    setup([], shopLineage({ classificationsTruncated: true }));
    renderPage(asking);
    await loaded();
    expect(screen.getByRole("alert")).toHaveTextContent("Too many classifications for one picture");
    expect(document.querySelector("[data-mark]")).toBeNull();
    expect(screen.queryByRole("button", { name: /^Results to check/ })).not.toBeInTheDocument();
  });

  test("the list selects a pair, and the panel says why and leads to the result's page", async () => {
    const user = userEvent.setup();
    const fetchMock = setup([], classified);
    renderPage(asking);
    await loaded();
    await user.click(screen.getByRole("button", { name: "Results to check (1)" }));
    await user.click(screen.getByRole("button", { name: "orders.customer_id to order_totals.customer_id" }));
    const panel = screen.getByRole("region", { name: "Flow from orders.customer_id to order_totals.customer_id" });
    expect(panel).toHaveFocus();
    expect(panel).toHaveTextContent(
      "orders.customer_id is marked GDPR and order_totals.customer_id, which is made from it, is not. Check whether order_totals.customer_id should be marked too.",
    );
    expect(within(panel).getByRole("link", { name: "Open order_totals.customer_id" })).toHaveAttribute("href", "/assets/32");
    expect(urls(fetchMock).filter((url) => url.includes("suggestion"))).toEqual([]);
  });
});

describe("what is decided about a result, from the picture", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  const pairToCheck = "Flow from orders.customer_id to order_totals.customer_id";
  const markButton = "Mark order_totals.customer_id as GDPR too";

  /** The panel of the one pair to check, as a signed-in person who is no administrator: the token names no role. */
  async function openPairToCheck(user: ReturnType<typeof userEvent.setup>) {
    await loaded();
    await user.click(screen.getByRole("button", { name: "Results to check (1)" }));
    await user.click(screen.getByRole("button", { name: "orders.customer_id to order_totals.customer_id" }));
    return screen.getByRole("region", { name: pairToCheck });
  }

  test("one press marks the result, and the keyboard stays in the panel when the button leaves", async () => {
    const user = userEvent.setup();
    let answer = classified;
    const bodies: unknown[] = [];
    setup([
      { match: "/api/v1/lineage", respond: (url) => answering(answer)(url) },
      {
        method: "POST",
        match: "/api/v1/assets/metadata",
        respond: (_url, init) => {
          bodies.push(JSON.parse(String(init?.body)));
          const marked = { classification: classificationRef(), tableIds: [], columnIds: [12, 22, 32], toCheck: [{ fromId: 32, toId: 41 }], exempt: [] };
          answer = shopLineage({ classifications: [marked] });
          return jsonResponse(200, { changed: 1, unchanged: 0 });
        },
      },
    ]);
    renderPage(asking);
    const panel = await openPairToCheck(user);
    await user.click(within(panel).getByRole("button", { name: markButton }));
    await waitFor(() => expect(within(panel).queryByRole("button", { name: markButton })).not.toBeInTheDocument());
    expect(bodies).toEqual([{ assetIds: [32], addClassificationIds: [classificationRef().id] }]);
    expect(panel).toHaveFocus();
    expect(panel).not.toHaveTextContent("is not. Check whether");
    expect(row("order_totals", "customer_id")).toHaveAttribute("data-mark", "carries");
    // Marked, it passes it on: the list under the canvas now names the next result, and not this one.
    expect(screen.queryByRole("button", { name: "orders.customer_id to order_totals.customer_id" })).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "order_totals.customer_id to customer_totals.customer_id" })).toBeInTheDocument();
    await waitFor(() => expect(showSuccessToast).toHaveBeenCalledWith("Result marked"));
  });

  /** `classified` as it is answered once the pair is gone from the results to check, and nothing else has changed. */
  const without = (columnIds: number[] = [12, 22]) =>
    shopLineage({ classifications: [{ classification: classificationRef(), tableIds: [], columnIds, toCheck: [], exempt: [] }] });
  const exempted = shopLineage({
    classifications: [
      { classification: classificationRef(), tableIds: [], columnIds: [12, 22], toCheck: [], exempt: [{ id: 7, fromId: 12, toId: 32 }] },
    ],
  });
  const lacksButton = "It does not need GDPR…";
  const panelNow = () => screen.getByRole("region", { name: pairToCheck });
  const lineageRoute = (answer: () => LineageAnswer): MockRoute => ({
    match: "/api/v1/lineage",
    respond: (url) => answering(answer())(url),
  });
  const exemption = (note: string | null) => ({
    id: 7,
    from: ref({ id: 12, kind: "COLUMN", name: "customer_id", path: "shop.public.orders.customer_id", tableId: 1 }),
    to: ref({ id: 32, kind: "COLUMN", name: "customer_id", path: "shop.public.order_totals.customer_id", tableId: 3 }),
    classification: classificationRef(),
    note,
    createdAt: 1_700_000_000_000,
    createdByName: "Alice",
  });
  const exemptionRoute = (note: string | null = "A hash, **not** the number"): MockRoute => ({
    match: "/api/v1/lineage/exemptions/7",
    respond: () => jsonResponse(200, exemption(note)),
  });
  /** An answer that arrives when the test says so. */
  function held() {
    let release: (response: Response) => void = () => {};
    const promise = new Promise<Response>((resolve) => {
      release = resolve;
    });
    return { promise, release: (status: number, body: unknown = { title: "no" }) => release(jsonResponse(status, body)) };
  }
  /** As a browser may with a button that is disabled while it waits; happy-dom leaves the focus on it, and will not blur it. */
  const loseTheKeyboard = () =>
    act(() => {
      const passing = document.body.appendChild(document.createElement("input"));
      passing.focus();
      passing.remove();
    });
  const openExempted = async (user: ReturnType<typeof userEvent.setup>) => {
    await loaded();
    await user.click(screen.getByRole("button", { name: "Results to check (0)" }));
    await user.click(screen.getByRole("button", { name: "orders.customer_id to order_totals.customer_id" }));
    return panelNow();
  };

  test.each([
    [404, "The result is no longer in the catalog."],
    [400, "Either the classification no longer exists, or the result already has 50 classifications, the most it can."],
  ])("a mark answered with %s says why and reads what is there again", async (status, text) => {
    const user = userEvent.setup();
    const fetchMock = setup([{ method: "POST", match: "/api/v1/assets/metadata", respond: () => jsonResponse(status, { title: "no" }) }], classified);
    renderPage(asking);
    const panel = await openPairToCheck(user);
    const before = lineageCalls(fetchMock).length;
    await user.click(within(panel).getByRole("button", { name: markButton }));
    expect(await within(panel).findByRole("alert")).toHaveTextContent(text);
    await waitFor(() => expect(lineageCalls(fetchMock)).toHaveLength(before + 1));
    expect(within(panel).getByRole("button", { name: markButton })).toBeEnabled();
    // Said in its panel, so not above the picture as well, and gone for good once the person has left it.
    expect(screen.getAllByRole("alert")).toHaveLength(1);
    await user.click(within(panel).getByRole("button", { name: "Back to the flow" }));
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("a refused mark whose button the new answer takes away is still said, and the panel has the keyboard", async () => {
    const user = userEvent.setup();
    let answer = classified;
    setup([
      lineageRoute(() => answer),
      {
        method: "POST",
        match: "/api/v1/assets/metadata",
        respond: () => {
          answer = shopLineage();
          return jsonResponse(400, { title: "no" });
        },
      },
    ]);
    renderPage(asking);
    const panel = await openPairToCheck(user);
    await user.click(within(panel).getByRole("button", { name: markButton }));
    await waitFor(() => expect(within(panel).queryByRole("button", { name: markButton })).not.toBeInTheDocument());
    expect(within(panel).getByRole("alert")).toHaveTextContent("Either the classification no longer exists");
    expect(panel).toHaveFocus();
  });

  test("a failure gives the keyboard back to the button it was taken from, and reads nothing again for a 500", async () => {
    const user = userEvent.setup();
    const answer = held();
    const fetchMock = setup([{ method: "POST", match: "/api/v1/assets/metadata", respond: () => answer.promise }], classified);
    renderPage(asking);
    const panel = await openPairToCheck(user);
    const before = lineageCalls(fetchMock).length;
    await user.click(within(panel).getByRole("button", { name: markButton }));
    await loseTheKeyboard();
    expect(document.body).toHaveFocus();
    await act(async () => answer.release(500));
    expect(await within(panel).findByRole("alert")).toHaveTextContent("Save failed (500)");
    await waitFor(() => expect(within(panel).getByRole("button", { name: markButton })).toHaveFocus());
    expect(lineageCalls(fetchMock)).toHaveLength(before);
  });

  test.each([
    ["Back to the flow", "Back to the flow"],
    ["the close button", "Close details"],
  ])("a failure that comes after %s is said above the picture, until dismissed", async (_how, control) => {
    const user = userEvent.setup();
    const answer = held();
    setup([{ method: "POST", match: "/api/v1/assets/metadata", respond: () => answer.promise }], classified);
    renderPage(asking);
    const panel = await openPairToCheck(user);
    await user.click(within(panel).getByRole("button", { name: markButton }));
    await user.click(within(panel).getByRole("button", { name: control }));
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    await act(async () => answer.release(500));
    const alert = await screen.findByRole("alert");
    expect(alert).toHaveTextContent("Not saved for order_totals.customer_id");
    expect(alert).toHaveTextContent("Save failed (500)");
    await user.click(within(alert).getByRole("button", { name: "Dismiss this note" }));
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("a failure whose pair the new answer has not got at all is said above the picture", async () => {
    const user = userEvent.setup();
    let answer = classified;
    setup([
      lineageRoute(() => answer),
      {
        method: "POST",
        match: "/api/v1/assets/metadata",
        respond: () => {
          const shop = shopLineage();
          answer = { ...shop, links: shop.links.filter((link) => link.id !== 3) };
          return jsonResponse(404, { title: "no" });
        },
      },
    ]);
    renderPage(asking);
    const panel = await openPairToCheck(user);
    await user.click(within(panel).getByRole("button", { name: markButton }));
    await waitFor(() => expect(screen.queryByRole("region", { name: pairToCheck })).not.toBeInTheDocument());
    expect(screen.getByRole("alert")).toHaveTextContent("The result is no longer in the catalog.");
  });

  test("a result is said not to need the classification, with a reason, and the keyboard stays in the panel", async () => {
    const user = userEvent.setup();
    let answer = classified;
    const bodies: unknown[] = [];
    setup([
      lineageRoute(() => answer),
      exemptionRoute(),
      {
        method: "POST",
        match: "/api/v1/lineage/exemptions",
        respond: (_url, init) => {
          bodies.push(JSON.parse(String(init?.body)));
          answer = exempted;
          return jsonResponse(201, exemption(null));
        },
      },
    ]);
    renderPage(asking);
    const panel = await openPairToCheck(user);
    await user.click(within(panel).getByRole("button", { name: lacksButton }));
    const dialog = await screen.findByRole("dialog", { name: "order_totals.customer_id does not need GDPR" });
    expect(dialog).toHaveTextContent(
      "Use this when order_totals.customer_id holds nothing that calls for GDPR, for example only yes or no made from an e-mail address. It leaves the results to check for the source orders.customer_id only: a new source is listed again. You can take it back.",
    );
    const why = within(dialog).getByRole("textbox", { name: "Why (optional)" });
    expect(why).toHaveAccessibleDescription("Do not paste data.");
    expect(why).toHaveAttribute("maxlength", "2000");
    await user.type(why, "  A hash  ");
    await user.click(within(dialog).getByRole("button", { name: "Save" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(bodies).toEqual([{ fromId: 12, toId: 32, classificationId: 1, note: "A hash" }]);
    await waitFor(() => expect(showSuccessToast).toHaveBeenCalledWith("Taken off the results to check"));
    expect(panel).toHaveFocus();
    expect(within(panel).queryByRole("button", { name: lacksButton })).not.toBeInTheDocument();
    expect(within(panel).queryByRole("button", { name: markButton })).not.toBeInTheDocument();
    expect(panel).toHaveTextContent("Somebody checked it and said that it does not need it.");
  });

  test("a reason that is left empty is none, and cancelling gives the keyboard back to the button", async () => {
    const user = userEvent.setup();
    const bodies: unknown[] = [];
    setup(
      [
        {
          method: "POST",
          match: "/api/v1/lineage/exemptions",
          respond: (_url, init) => {
            bodies.push(JSON.parse(String(init?.body)));
            return jsonResponse(500, { title: "no" });
          },
        },
      ],
      classified,
    );
    renderPage(asking);
    const panel = await openPairToCheck(user);
    const opener = within(panel).getByRole("button", { name: lacksButton });
    await user.click(opener);
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(opener).toHaveFocus());
    expect(bodies).toEqual([]);
    await user.click(opener);
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Save" }));
    expect(await within(screen.getByRole("dialog")).findByRole("alert")).toHaveTextContent("Save failed (500)");
    expect(bodies).toEqual([{ fromId: 12, toId: 32, classificationId: 1, note: null }]);
    // Said in the dialog, and not a second time once it is closed.
    await user.click(within(screen.getByRole("dialog")).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test.each([
    [409, "It is no longer so: this has been decided already, or there is nothing left to check here.", without(), true],
    [404, "One of the two columns is no longer in the catalog.", without(), true],
    [400, "Either the classification no longer exists, or the reason holds characters that cannot be saved.", classified, false],
  ])("a decision refused with %s says why and reads what is there again", async (status, text, next, over) => {
    const user = userEvent.setup();
    let answer = classified;
    const fetchMock = setup([
      lineageRoute(() => answer),
      {
        method: "POST",
        match: "/api/v1/lineage/exemptions",
        respond: () => {
          answer = next;
          return jsonResponse(status, { title: "no" });
        },
      },
    ]);
    renderPage(asking);
    const panel = await openPairToCheck(user);
    const before = lineageCalls(fetchMock).length;
    await user.click(within(panel).getByRole("button", { name: lacksButton }));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Save" }));
    expect(await within(dialog).findByRole("alert")).toHaveTextContent(text);
    expect(lineageCalls(fetchMock)).toHaveLength(before + 1);
    // What would be answered the same is not offered again.
    expect(within(dialog).getByRole("button", { name: "Save" }).hasAttribute("disabled")).toBe(over);
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    // The opener, or the panel where the new answer took the opener away.
    await waitFor(() => expect(over ? panel : within(panel).getByRole("button", { name: lacksButton })).toHaveFocus());
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("the dialog stays while the answer is awaited, and what failed gives the keyboard back to Save", async () => {
    const user = userEvent.setup();
    const answer = held();
    setup([{ method: "POST", match: "/api/v1/lineage/exemptions", respond: () => answer.promise }], classified);
    renderPage(asking, { portals: true });
    const panel = await openPairToCheck(user);
    await user.click(within(panel).getByRole("button", { name: lacksButton }));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Save" }));
    expect(within(dialog).getByRole("button", { name: "Cancel" })).toBeDisabled();
    // From inside the dialog: React hands the key on to the panel around it, which it is not meant for.
    fireEvent.keyDown(within(dialog).getByRole("textbox", { name: "Why (optional)" }), { key: "Escape" });
    expect(screen.getByRole("dialog")).toBeInTheDocument();
    expect(panel).toBeInTheDocument();
    await loseTheKeyboard();
    await act(async () => answer.release(500));
    await waitFor(() => expect(within(dialog).getByRole("button", { name: "Save" })).toHaveFocus());
  });

  test("a decided pair says who and why, read only when it is opened, and the reason as it was typed", async () => {
    const user = userEvent.setup();
    const fetchMock = setup([exemptionRoute()], exempted);
    renderPage(asking);
    await loaded();
    const decisionCalls = () => urls(fetchMock).filter((url) => url.startsWith("/api/v1/lineage/exemptions"));
    expect(decisionCalls()).toEqual([]);
    const panel = await openExempted(user);
    expect(panel).toHaveTextContent(
      "order_totals.customer_id is not marked GDPR, although it is made from orders.customer_id, which is.",
    );
    expect(await within(panel).findByText("Reason: A hash, **not** the number")).toBeInTheDocument();
    expect(panel).toHaveTextContent("Who decided: Alice, ");
    expect(decisionCalls()).toEqual(["/api/v1/lineage/exemptions/7"]);
    expect(within(panel).queryByRole("button", { name: markButton })).not.toBeInTheDocument();
    expect(within(panel).queryByRole("button", { name: lacksButton })).not.toBeInTheDocument();
  });

  test.each([
    ["without a reason", { status: 200, body: { ...exemption(null), createdByName: null } }, "No reason was given."],
    ["that is gone", { status: 404, body: { title: "no" } }, "This decision has been taken back."],
    ["that cannot be read", { status: 500, body: { title: "no" } }, "Who decided this, and why, could not be loaded"],
  ])("a decision %s says so", async (_what, respond, text) => {
    const user = userEvent.setup();
    setup([{ match: "/api/v1/lineage/exemptions/7", respond }], exempted);
    renderPage(asking);
    const panel = await openExempted(user);
    expect(await within(panel).findByText(text)).toBeInTheDocument();
  });

  test("taking a decision back asks first, then the pair is to check again and the panel has the keyboard", async () => {
    const user = userEvent.setup();
    let answer = exempted;
    let deleted = 0;
    setup([
      lineageRoute(() => answer),
      exemptionRoute(),
      {
        method: "DELETE",
        match: "/api/v1/lineage/exemptions/7",
        respond: () => {
          deleted += 1;
          answer = classified;
          return new Response(null, { status: 204 });
        },
      },
    ]);
    renderPage(asking, { portals: true });
    const panel = await openExempted(user);
    const opener = within(panel).getByRole("button", { name: "Take it back" });
    await user.click(opener);
    const dialog = await screen.findByRole("dialog", { name: "Take the decision back?" });
    expect(dialog).toHaveTextContent("order_totals.customer_id will be listed again as a result to check for GDPR, and any reason written for the decision goes with it.");
    fireEvent.keyDown(within(dialog).getByRole("button", { name: "Cancel" }), { key: "Escape" });
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(panel).toBeInTheDocument();
    await waitFor(() => expect(opener).toHaveFocus());
    await user.click(opener);
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(opener).toHaveFocus());
    expect(deleted).toBe(0);
    await user.click(opener);
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Take it back" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    await waitFor(() => expect(showSuccessToast).toHaveBeenCalledWith("Back among the results to check"));
    expect(deleted).toBe(1);
    expect(panel).toHaveFocus();
    expect(within(panel).getByRole("button", { name: markButton })).toBeInTheDocument();
    expect(within(panel).queryByRole("button", { name: "Take it back" })).not.toBeInTheDocument();
  });

  test("taking back what is no longer there says so, reads again and leaves the keyboard in the panel", async () => {
    const user = userEvent.setup();
    let answer = exempted;
    const refusal = held();
    setup([
      lineageRoute(() => answer),
      exemptionRoute(),
      { method: "DELETE", match: "/api/v1/lineage/exemptions/7", respond: () => refusal.promise },
    ]);
    renderPage(asking, { portals: true });
    const panel = await openExempted(user);
    await user.click(within(panel).getByRole("button", { name: "Take it back" }));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Take it back" }));
    fireEvent.keyDown(within(dialog).getByRole("button", { name: "Cancel" }), { key: "Escape" });
    expect(screen.getByRole("dialog")).toBeInTheDocument();
    expect(panel).toBeInTheDocument();
    await loseTheKeyboard();
    answer = shopLineage();
    await act(async () => refusal.release(404));
    expect(await within(dialog).findByRole("alert")).toHaveTextContent("It is no longer so: the decision is not there any more.");
    // The new answer has not got the classification at all: what is asked keeps its name.
    expect(dialog).toHaveTextContent("listed again as a result to check for GDPR, and any reason");
    // Asking again would be answered the same.
    expect(within(dialog).getByRole("button", { name: "Take it back" })).toBeDisabled();
    await waitFor(() => expect(within(dialog).getByRole("button", { name: "Cancel" })).toHaveFocus());
    expect(within(panel).queryByRole("button", { name: "Take it back", hidden: true })).not.toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(panel).toHaveFocus());
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  const pairButton = "orders.customer_id to order_totals.customer_id";
  const otherPairButton = "orders.id to order_totals.order_id";
  /** A route for marks that are answered when the test says so, one answer for each press. */
  const heldMarks = () => {
    const answers = [held(), held()];
    let presses = 0;
    const route: MockRoute = { method: "POST", match: "/api/v1/assets/metadata", respond: () => answers[presses++].promise };
    return { route, answers };
  };
  /** Away from the pair and back to it, which leaves the panel with nothing under way of its own. */
  const leaveAndReturn = async (user: ReturnType<typeof userEvent.setup>) => {
    await user.click(within(panelNow()).getByRole("button", { name: "Back to the flow" }));
    await user.click(screen.getByRole("button", { name: pairButton }));
    return panelNow();
  };

  test("a save that is tried again and succeeds takes the failure of the first try away", async () => {
    const user = userEvent.setup();
    let answer = classified;
    let tries = 0;
    setup([
      lineageRoute(() => answer),
      exemptionRoute(),
      {
        method: "POST",
        match: "/api/v1/lineage/exemptions",
        respond: () => {
          tries += 1;
          if (tries === 1) return jsonResponse(500, { title: "no" });
          answer = exempted;
          return jsonResponse(201, exemption(null));
        },
      },
    ]);
    renderPage(asking);
    const panel = await openPairToCheck(user);
    await user.click(within(panel).getByRole("button", { name: lacksButton }));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Save" }));
    expect(await within(dialog).findByRole("alert")).toHaveTextContent("Save failed (500)");
    await user.click(within(dialog).getByRole("button", { name: "Save" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    await waitFor(() => expect(panel).toHaveTextContent("Somebody checked it"));
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("taking back that is tried again and succeeds takes the failure of the first try away", async () => {
    const user = userEvent.setup();
    let answer = exempted;
    let tries = 0;
    setup([
      lineageRoute(() => answer),
      exemptionRoute(),
      {
        method: "DELETE",
        match: "/api/v1/lineage/exemptions/7",
        respond: () => {
          tries += 1;
          if (tries === 1) return jsonResponse(500, { title: "no" });
          answer = classified;
          return new Response(null, { status: 204 });
        },
      },
    ]);
    renderPage(asking);
    const panel = await openExempted(user);
    await user.click(within(panel).getByRole("button", { name: "Take it back" }));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Take it back" }));
    expect(await within(dialog).findByRole("alert")).toHaveTextContent("Save failed (500)");
    await user.click(within(dialog).getByRole("button", { name: "Take it back" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    await waitFor(() => expect(within(panel).getByRole("button", { name: markButton })).toBeInTheDocument());
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("a mark that succeeds takes away the failure of an earlier press on the same result", async () => {
    const user = userEvent.setup();
    const marks = heldMarks();
    setup([marks.route], classified);
    renderPage(asking);
    await user.click(within(await openPairToCheck(user)).getByRole("button", { name: markButton }));
    const panel = await leaveAndReturn(user);
    await user.click(within(panel).getByRole("button", { name: markButton }));
    await act(async () => marks.answers[0].release(500));
    expect(await within(panel).findByRole("alert")).toHaveTextContent("Save failed (500)");
    await act(async () => marks.answers[1].release(200, { changed: 1, unchanged: 0 }));
    await waitFor(() => expect(screen.queryByRole("alert")).not.toBeInTheDocument());
  });

  test("a failure is of its classification: the warning of another does not say it", async () => {
    const user = userEvent.setup();
    const pci = classificationRef({ id: 2, key: "pci", name: "PCI DSS" });
    const twice = shopLineage({
      classifications: [
        ...classified.classifications,
        { classification: pci, tableIds: [], columnIds: [12], toCheck: [{ fromId: 12, toId: 32 }], exempt: [] },
      ],
    });
    setup([{ method: "POST", match: "/api/v1/assets/metadata", respond: () => jsonResponse(500, { title: "no" }) }], twice);
    renderPage(asking);
    const panel = await openPairToCheck(user);
    await user.click(within(panel).getByRole("button", { name: markButton }));
    expect(await within(panel).findByRole("alert")).toHaveTextContent("Save failed (500)");
    await user.click(screen.getByRole("combobox", { name: "Colouring" }));
    await user.click(await screen.findByRole("option", { name: "PCI DSS, to check: 1" }));
    expect(within(panel).getByRole("button", { name: "Mark order_totals.customer_id as PCI DSS too" })).toBeInTheDocument();
    expect(within(panel).queryByRole("alert")).not.toBeInTheDocument();
    expect(screen.getByRole("alert")).toHaveTextContent("Not saved for order_totals.customer_id");
    // It has not been read in a panel of its own, so leaving the pair does not forget it.
    await user.click(within(panel).getByRole("button", { name: "Back to the flow" }));
    expect(screen.getByRole("alert")).toHaveTextContent("Save failed (500)");
  });

  test("while a mark is awaited the other answer cannot be opened", async () => {
    const user = userEvent.setup();
    const marks = heldMarks();
    setup([marks.route], classified);
    renderPage(asking);
    const panel = await openPairToCheck(user);
    await user.click(within(panel).getByRole("button", { name: markButton }));
    expect(within(panel).getByRole("button", { name: lacksButton })).toBeDisabled();
    await act(async () => marks.answers[0].release(500));
    expect(await within(panel).findByRole("alert")).toHaveTextContent("Save failed (500)");
    expect(within(panel).getByRole("button", { name: lacksButton })).toBeEnabled();
  });

  test("while a decision is saved the mark cannot be pressed", async () => {
    const user = userEvent.setup();
    const answer = held();
    setup([{ method: "POST", match: "/api/v1/lineage/exemptions", respond: () => answer.promise }], classified);
    renderPage(asking);
    const panel = await openPairToCheck(user);
    await user.click(within(panel).getByRole("button", { name: lacksButton }));
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Save" }));
    expect(within(panel).getByRole("button", { name: markButton, hidden: true })).toBeDisabled();
    await act(async () => answer.release(500));
  });

  test("closing the dialog forgets only what the dialog said, not a mark that failed meanwhile", async () => {
    const user = userEvent.setup();
    const marks = heldMarks();
    setup([marks.route], classified);
    renderPage(asking);
    await user.click(within(await openPairToCheck(user)).getByRole("button", { name: markButton }));
    const panel = await leaveAndReturn(user);
    await user.click(within(panel).getByRole("button", { name: lacksButton }));
    const dialog = await screen.findByRole("dialog");
    await act(async () => marks.answers[0].release(500));
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(within(panel).getByRole("alert")).toHaveTextContent("Save failed (500)");
  });

  test("a press on another result leaves the failure of the first to be said", async () => {
    const user = userEvent.setup();
    const marks = heldMarks();
    const twoResults = shopLineage({
      classifications: [
        { ...classified.classifications[0], columnIds: [11, 12, 22], toCheck: [{ fromId: 12, toId: 32 }, { fromId: 11, toId: 31 }] },
      ],
    });
    setup([marks.route], twoResults);
    renderPage(asking);
    await loaded();
    await user.click(screen.getByRole("button", { name: "Results to check (2)" }));
    await user.click(screen.getByRole("button", { name: pairButton }));
    await user.click(within(panelNow()).getByRole("button", { name: markButton }));
    await user.click(screen.getByRole("button", { name: otherPairButton }));
    await act(async () => marks.answers[0].release(500));
    expect(await screen.findByRole("alert")).toHaveTextContent("Not saved for order_totals.customer_id");
    await user.click(screen.getByRole("button", { name: "Mark order_totals.order_id as GDPR too" }));
    expect(screen.getByRole("alert")).toHaveTextContent("Not saved for order_totals.customer_id");
    await act(async () => marks.answers[1].release(200, { changed: 1, unchanged: 0 }));
    expect(screen.getByRole("alert")).toHaveTextContent("Not saved for order_totals.customer_id");
  });

  test("a decision that turns out to be gone reads the lineage again, and the panel has the keyboard", async () => {
    const user = userEvent.setup();
    let answer = exempted;
    const facts = held();
    setup([lineageRoute(() => answer), { match: "/api/v1/lineage/exemptions/7", respond: () => facts.promise }]);
    renderPage(asking);
    const panel = await openExempted(user);
    act(() => within(panel).getByRole("button", { name: "Take it back" }).focus());
    answer = classified;
    await act(async () => facts.release(404));
    await waitFor(() => expect(within(panel).queryByRole("button", { name: "Take it back" })).not.toBeInTheDocument());
    expect(within(panel).getByRole("button", { name: markButton })).toBeInTheDocument();
    expect(panel).toHaveFocus();
  });

  test("the panel of a pair that is not to check says nothing of it", async () => {
    const user = userEvent.setup();
    setup([], classified);
    renderPage(asking);
    await loaded();
    await user.click(edge("c:22:33")!);
    const panel = screen.getByRole("region", { name: /^Flow from/ });
    expect(panel).not.toHaveTextContent("is not. Check whether");
    expect(within(panel).queryByRole("link", { name: /^Open / })).not.toBeInTheDocument();
    expect(within(panel).queryByRole("button", { name: /^Mark / })).not.toBeInTheDocument();
  });

  test("the panel of a flow says in words which of its pairs are to check", async () => {
    const user = userEvent.setup();
    setup([], classified);
    renderPage(asking);
    await loaded();
    await user.click(screen.getByRole("button", { name: /^Flows shown/ }));
    await user.click(screen.getByRole("button", { name: "orders to order_totals, column links: 2" }));
    const panel = screen.getByRole("region", { name: "Flow from orders to order_totals" });
    expect(within(panel).getByRole("button", { name: "id to order_id" })).toHaveTextContent(/^id to order_id$/);
    const flagged = within(panel).getByRole("button", { name: "customer_id to customer_id, to check" });
    expect(flagged).toHaveTextContent("customer_id to customer_id, to check");
    await user.click(flagged);
    expect(screen.getByRole("region", { name: "Flow from orders.customer_id to order_totals.customer_id" })).toBeInTheDocument();
  });

  test("the panel of a table says of a column that is to check why", async () => {
    const user = userEvent.setup();
    setup([], classified);
    renderPage(asking);
    await loaded();
    await user.click(within(box("order_totals")).getByRole("button", { name: /^order_totals / }));
    const panel = screen.getByRole("region", { name: "Details of order_totals" });
    expect(within(panel).getByRole("button", { name: /^customer_id/ })).toHaveAccessibleDescription(
      "Not marked GDPR, though made from data that is",
    );
    expect(within(panel).getByRole("button", { name: /^items_total/ })).toHaveAccessibleDescription("Not marked GDPR");
  });

  test("the panel of a table says of each column whether it is marked", async () => {
    const user = userEvent.setup();
    setup([], classified);
    renderPage(asking);
    await loaded();
    await user.click(within(box("orders")).getByRole("button", { name: /^orders / }));
    const panel = screen.getByRole("region", { name: "Details of orders" });
    expect(within(panel).getByRole("button", { name: /^customer_id/ })).toHaveAccessibleDescription("Marked GDPR");
    expect(within(panel).getByRole("button", { name: /^id/ })).toHaveAccessibleDescription("Not marked GDPR");
  });
});

describe("the two views of the Lineage screen", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  test("an address of before the list of paths opens the picture, and reads no paths", async () => {
    const fetchMock = setup();
    renderPage("/lineage?databaseId=1&focusId=3&upstream=2&downstream=3");
    await drawn();
    expect(screen.getByRole("radio", { name: "Picture" })).toBeChecked();
    expect(pathCalls(fetchMock)).toEqual([]);
  });

  test("in the list of paths there is no canvas and the picture is not asked for; the switch writes the address", async () => {
    const user = userEvent.setup();
    const fetchMock = setup();
    renderPage("/lineage?view=paths");
    expect(await screen.findByRole("table", { name: "Paths" })).toBeInTheDocument();
    expect(screen.getByRole("radio", { name: "Paths" })).toBeChecked();
    expect(box("orders")).toBeNull();
    expect(screen.queryByText(/A line points in the direction the data flows/)).not.toBeInTheDocument();
    expect(lineageCalls(fetchMock)).toEqual([]);

    await user.click(screen.getByRole("radio", { name: "Picture" }));
    await drawn();
    expect(address().has("view")).toBe(false);
    expect(screen.queryByRole("table", { name: "Paths" })).not.toBeInTheDocument();
    await user.click(screen.getByRole("radio", { name: "Paths" }));
    expect(address().get("view")).toBe("paths");
  });

  test("each view keeps its own part of the address, and a panel does not come back with the picture", async () => {
    const user = userEvent.setup();
    setup();
    renderPage("/lineage?focusId=3&columnId=33");
    await user.click(await screen.findByRole("button", { name: headerName("order_totals") }));
    expect(screen.getByRole("region", { name: "Details of order_totals" })).toBeInTheDocument();
    await user.click(screen.getByRole("radio", { name: "Paths" }));
    expect(address().get("focusId")).toBe("3");
    expect(address().get("columnId")).toBe("33");
    await user.click(screen.getByRole("radio", { name: "Picture" }));
    await drawn();
    expect(screen.getByText("Focus: order_totals")).toBeInTheDocument();
    expect(screen.queryByRole("region", { name: "Details of order_totals" })).not.toBeInTheDocument();
    expect(screen.getByRole("radio", { name: "Picture" })).toHaveFocus();
  });

  test("a copied link of the list of paths says so", async () => {
    const user = userEvent.setup();
    const write = vi.fn(async () => undefined);
    Object.defineProperty(navigator, "clipboard", { configurable: true, value: { writeText: write } });
    setup();
    renderPage("/lineage?view=paths");
    await screen.findByRole("table", { name: "Paths" });
    await user.click(screen.getByRole("button", { name: "Copy link" }));
    expect(write).toHaveBeenCalledWith(`${window.location.origin}/lineage?upstream=3&downstream=3&view=paths&colorBy=none&filters=none`);
    Object.defineProperty(navigator, "clipboard", { configurable: true, value: undefined });
  });

  test("after the panel's 'Where the data ends up' the keyboard is above the list of paths", async () => {
    const user = userEvent.setup();
    setup();
    renderPage();
    await drawn();
    await user.click(header("order_totals"));
    await user.click(screen.getByRole("link", { name: "Where the data ends up" }));
    const above = (await screen.findByRole("combobox", { name: "From" })).closest("[tabindex='-1']");
    await waitFor(() => expect(above).toHaveFocus());
  });
});

describe("a server too busy to draw the lineage", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  test("a busy server is told, and asked again on request", async () => {
    const user = userEvent.setup();
    let calls = 0;
    const fetchMock = setup([
      { match: "/api/v1/lineage", respond: (url) => (calls++ === 0 ? jsonResponse(429, {}) : answering(shopLineage())(url)) },
    ]);
    renderPage("/lineage?focusId=1");
    const alert = await screen.findByRole("alert");
    expect(alert).toHaveTextContent("The lineage could not be loaded");
    expect(alert).toHaveTextContent("Too many pictures of the lineage are being read right now. Try again in a moment.");
    expect(alert).not.toHaveTextContent("429");
    expect(lineageCalls(fetchMock)).toHaveLength(1);
    await user.click(within(alert).getByRole("button", { name: "Try again" }));
    await drawn();
    expect(lineageCalls(fetchMock)).toHaveLength(2);
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    await waitFor(() => expect(controls()).toHaveFocus());
  });
});

describe("saved filters of lineage", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
    localStorage.setItem("hypatia.auth.userId", "1");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("keep the focus and the steps: opening one goes to them, and another step reads as modified", async () => {
    const user = userEvent.setup();
    const saved = savedFilter({ name: "Around orders", view: "LINEAGE", params: filterParams("focusId=1&upstream=2&downstream=3&colorBy=none") });
    const fetchMock = setup(savedFilterRoutes([saved]));
    renderPage();
    const picker = screen.getByRole("combobox", { name: "Saved filters" });
    await waitFor(() => expect(picker).toBeEnabled());
    await user.click(picker);
    await user.click(await screen.findByRole("option", { name: "Around orders" }));
    await waitFor(() => expect(asked(fetchMock).get("focusId")).toBe("1"));
    expect(asked(fetchMock).get("upstream")).toBe("2");
    expect(address().get("focusId")).toBe("1");
    expect(urls(fetchMock).some((url) => url.startsWith("/api/v1/saved-filters?view=LINEAGE&"))).toBe(true);
    await drawn();
    expect(screen.queryByText("Modified")).not.toBeInTheDocument();
    // The steps of a saved filter are its own, not what the person remembers.
    expect(localStorage.getItem("hypatia.viewSettings.lineage.upstream")).toBeNull();

    await user.click(screen.getByRole("button", { name: "One step fewer towards the sources" }));
    expect(await screen.findByText("Modified")).toBeInTheDocument();
    expect(picker).toHaveValue("Around orders");
  });
});
