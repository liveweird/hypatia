import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import { useLocation } from "react-router-dom";
import Graph from "./Graph";
import { ownerEntry, ownerRef, page } from "../test/assetFixtures";
import { classification, classificationRef } from "../test/databaseFixtures";
import { assetDetail, graph, graphEdge, graphNode } from "../test/graphFixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { renderWithProviders } from "../test/render";
import { fitBoundsCalls } from "../test/reactFlowStub";
import { filterParams, savedFilter, savedFilterRoutes } from "../test/savedFilterFixtures";

// React Flow needs DOM measurement happy-dom cannot give: the shared stub draws the real node faces as a list.
vi.mock("@xyflow/react", () => import("../test/reactFlowStub"));

// The real editor has its own test; a textarea keeps typing and Mod-Enter plain events.
vi.mock("../components/QueryEditor", () => ({
  default: ({
    value,
    onChange,
    onRun,
    ariaLabel,
    diagnostics,
  }: {
    value: string;
    onChange: (value: string) => void;
    onRun: () => void;
    ariaLabel: string;
    diagnostics: unknown[];
  }) => (
    <textarea
      aria-label={ariaLabel}
      data-diagnostics={diagnostics.length}
      value={value}
      onChange={(event) => onChange(event.target.value)}
      onKeyDown={(event) => {
        if ((event.ctrlKey || event.metaKey) && event.key === "Enter") onRun();
      }}
    />
  ),
}));

function Location() {
  const location = useLocation();
  return <output data-testid="location">{location.pathname + location.search}</output>;
}

type Setup = ReturnType<typeof setup>;

function setup(extra: MockRoute[] = []) {
  const fetchMock = mockFetch([
    ...extra,
    { match: "/api/v1/graph/positions", respond: { status: 200, body: { level: "TABLE", positions: [] } } },
    { match: "/api/v1/graph", respond: () => jsonResponse(200, graph()) },
    { match: "/api/v1/assets/10", respond: { status: 200, body: assetDetail({ id: 10, kind: "TABLE", name: "invoices" }) } },
    { match: "/api/v1/query/vocabulary", respond: { status: 200, body: { labels: [], relationships: [], examples: [] } } },
    { match: "/api/v1/query/check", method: "POST", respond: { status: 200, body: { valid: true, diagnostics: [] } } },
    { match: "/api/v1/databases", respond: { status: 200, body: page([]) } },
    { match: "/api/v1/classifications", respond: { status: 200, body: { items: [classification()] } } },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}

const graphCalls = (fetchMock: Setup) =>
  fetchMock.mock.calls.map(([url]) => String(url)).filter((url) => url.startsWith("/api/v1/graph?"));
const lastGraph = (fetchMock: Setup) => new URL(graphCalls(fetchMock).at(-1) ?? "", "http://x").searchParams;

function renderGraph(route = "/graph") {
  return renderWithProviders(
    <>
      <Graph />
      <Location />
    </>,
    { route },
  );
}

const location = () => screen.getByTestId("location").textContent;

describe("Graph page", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
    fitBoundsCalls.length = 0;
  });
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  test("draws a node per asset with its name and type, its edges, and fits the canvas to them", async () => {
    const fetchMock = setup();
    renderGraph();
    const invoices = await screen.findByTestId("node:10");
    expect(within(invoices).getByText("invoices")).toBeInTheDocument();
    expect(within(invoices).getByText("Table")).toBeInTheDocument();
    expect(screen.getByTestId("node:11")).toHaveTextContent("customers");
    expect(screen.getByTestId("edge:10>11")).toHaveAttribute("data-arrow", "true");
    await waitFor(() => expect(fitBoundsCalls.at(-1)).toEqual(["10", "11"]));
    expect(lastGraph(fetchMock).get("level")).toBe("TABLE");
    expect(lastGraph(fetchMock).has("focusId")).toBe(false);
  });

  test("a schema node says how many tables it holds, a column node its data type", async () => {
    setup([
      {
        match: "/api/v1/graph",
        respond: () =>
          jsonResponse(
            200,
            graph({
              level: "SCHEMA",
              nodes: [graphNode({ id: 1, kind: "SCHEMA", name: "public", schemaId: null, childCount: 3, tableType: null })],
              edges: [],
            }),
          ),
      },
    ]);
    renderGraph();
    expect(await screen.findByText("3 tables")).toBeInTheDocument();
  });

  test("names the classifications of a node for assistive technology", async () => {
    const gdpr = classificationRef();
    setup([{ match: "/api/v1/graph", respond: () => jsonResponse(200, graph({ nodes: [graphNode({ classifications: [gdpr] })], edges: [] })) }]);
    renderGraph();
    expect(await screen.findByRole("img", { name: `Classifications: ${gdpr.name}` })).toBeInTheDocument();
  });

  test("labels the schema each table sits in, and the database when several are shown", async () => {
    setup([
      {
        match: "/api/v1/graph",
        respond: () =>
          jsonResponse(
            200,
            graph({
              nodes: [
                graphNode({ id: 10 }),
                graphNode({ id: 11, name: "contacts", databaseId: 2, databaseName: "crm", schemaId: 8, schemaName: "sales" }),
              ],
              edges: [],
            }),
          ),
      },
    ]);
    renderGraph();
    await screen.findByTestId("node:10");
    const portal = screen.getByTestId("viewport-portal");
    const frames = Array.from(portal.querySelectorAll("[data-frame]")).map((f) => [f.getAttribute("data-frame"), f.textContent]);
    expect(frames).toEqual([
      ["database", "billing"],
      ["database", "crm"],
      ["schema", "public"],
      ["schema", "sales"],
    ]);
  });

  test("the legend names each kind of link", async () => {
    setup();
    renderGraph();
    const legend = await screen.findByRole("list", { name: "Legend" });
    expect(within(legend).getByText("Reference")).toBeInTheDocument();
    expect(within(legend).getByText("Lineage")).toBeInTheDocument();
    expect(within(legend).getByText("Duplicate")).toBeInTheDocument();
  });

  test("edges: lineage is dashed and turned toward the derived asset, a duplicate dotted without an arrow, counts shown", async () => {
    setup([
      {
        match: "/api/v1/graph",
        respond: () =>
          jsonResponse(
            200,
            graph({
              edges: [
                graphEdge({ kind: "DERIVED_FROM", sourceId: 10, targetId: 11, count: 3 }),
                graphEdge({ kind: "DUPLICATES", sourceId: 10, targetId: 11 }),
              ],
            }),
          ),
      },
    ]);
    renderGraph();
    const lineage = await screen.findByTestId("edge:11>10");
    expect(lineage).toHaveTextContent("×3");
    expect(lineage).toHaveAttribute("data-dash", "8 4");
    expect(lineage).toHaveAttribute("data-arrow", "true");
    const duplicate = screen.getByTestId("edge:10>11");
    expect(duplicate).toHaveAttribute("data-dash", "2 4");
    expect(duplicate).toHaveAttribute("data-arrow", "false");
  });

  describe("levels", () => {
    test("the segmented control sends the level; columns need a focus", async () => {
      const fetchMock = setup();
      renderGraph();
      await screen.findByTestId("node:10");
      const levels = screen.getByRole("radiogroup", { name: "Level" });
      expect(within(levels).getByRole("radio", { name: "Columns" })).toBeDisabled();
      await userEvent.setup().click(within(levels).getByText("Schemas"));
      await waitFor(() => expect(lastGraph(fetchMock).get("level")).toBe("SCHEMA"));
    });
  });

  describe("filters", () => {
    test("the asset filters narrow the request", async () => {
      const fetchMock = setup();
      renderGraph();
      const user = userEvent.setup();
      await screen.findByTestId("node:10");
      await user.click(screen.getByRole("button", { name: /Filters/ }));
      await user.type(screen.getByRole("textbox", { name: "Name or description" }), "inv");
      await waitFor(() => expect(lastGraph(fetchMock).get("q")).toBe("inv"));
    });
  });

  describe("link kinds and only linked, above the graph", () => {
    const LAST = "At least one kind of link stays on.";
    const kind = (name: string) => within(screen.getByRole("group", { name: "Link kinds" })).getByRole("checkbox", { name });
    const onKinds = () => ["Reference", "Lineage", "Duplicate"].filter((name) => (kind(name) as HTMLInputElement).checked);

    test("three toggles stand beside the level control, all on, with the drawer closed and nothing asked about kinds", async () => {
      const fetchMock = setup();
      renderGraph();
      await screen.findByTestId("node:10");
      expect(screen.getByRole("button", { name: /Filters/ })).toHaveAttribute("aria-expanded", "false");
      expect(within(screen.getByRole("group", { name: "Link kinds" })).getAllByRole("checkbox")).toHaveLength(3);
      expect(onKinds()).toEqual(["Reference", "Lineage", "Duplicate"]);
      expect(screen.getByRole("switch", { name: "Only linked" })).not.toBeChecked();
      expect(lastGraph(fetchMock).has("linkKind")).toBe(false);
    });

    test("a click hides a kind and another shows it again; with all three on nothing is asked about kinds", async () => {
      const fetchMock = setup();
      renderGraph();
      const user = userEvent.setup();
      await screen.findByTestId("node:10");
      await user.click(kind("Lineage"));
      await waitFor(() => expect(lastGraph(fetchMock).getAll("linkKind")).toEqual(["REFERENCES", "DUPLICATES"]));
      expect(location()).toBe("/graph?linkKind=REFERENCES&linkKind=DUPLICATES");
      expect(onKinds()).toEqual(["Reference", "Duplicate"]);
      await user.click(kind("Lineage"));
      await waitFor(() => expect(location()).toBe("/graph"));
      await waitFor(() => expect(lastGraph(fetchMock).has("linkKind")).toBe(false));
      expect(onKinds()).toEqual(["Reference", "Lineage", "Duplicate"]);
      expect(localStorage.getItem("hypatia.viewSettings.graph.linkKinds")).toBe("[]");
    });

    test("the keyboard toggles a kind", async () => {
      const fetchMock = setup();
      renderGraph();
      const user = userEvent.setup();
      await screen.findByTestId("node:10");
      kind("Duplicate").focus();
      await user.keyboard(" ");
      await waitFor(() => expect(lastGraph(fetchMock).getAll("linkKind")).toEqual(["REFERENCES", "DERIVED_FROM"]));
    });

    test("a link naming all three kinds shows them all on, and hiding one leaves the other two", async () => {
      const fetchMock = setup();
      renderGraph("/graph?linkKind=DUPLICATES&linkKind=REFERENCES&linkKind=DERIVED_FROM");
      await screen.findByTestId("node:10");
      expect(onKinds()).toEqual(["Reference", "Lineage", "Duplicate"]);
      await userEvent.setup().click(kind("Reference"));
      await waitFor(() => expect(lastGraph(fetchMock).getAll("linkKind")).toEqual(["DERIVED_FROM", "DUPLICATES"]));
    });

    test("the last kind on stays on, keeps the focus and says why to the pointer, the keyboard and a screen reader", async () => {
      const fetchMock = setup();
      renderGraph("/graph?linkKind=DERIVED_FROM");
      const user = userEvent.setup();
      await screen.findByTestId("node:10");
      expect(onKinds()).toEqual(["Lineage"]);
      const last = kind("Lineage");
      expect(last).toBeEnabled();
      expect(last).toHaveAttribute("aria-disabled", "true");
      expect(last).toHaveAccessibleDescription(LAST);
      expect(kind("Reference")).not.toHaveAttribute("aria-disabled");
      expect(kind("Reference")).not.toHaveAccessibleDescription();
      expect(screen.queryByRole("tooltip")).not.toBeInTheDocument();

      // The pointer, over the chip as it is seen.
      const label = within(screen.getByRole("group", { name: "Link kinds" })).getByText("Lineage");
      await user.hover(label);
      expect(await screen.findByRole("tooltip")).toHaveTextContent(LAST);
      await user.unhover(label);
      await waitFor(() => expect(screen.queryByRole("tooltip")).not.toBeInTheDocument());

      // The keyboard: it is reached by Tab, and neither Space nor a click changes anything.
      kind("Reference").focus();
      await user.tab();
      expect(last).toHaveFocus();
      expect(await screen.findByRole("tooltip")).toHaveTextContent(LAST);
      const asked = graphCalls(fetchMock).length;
      await user.keyboard(" ");
      await user.click(last);
      expect(last).toBeChecked();
      expect(last).toHaveFocus();
      expect(location()).toBe("/graph?linkKind=DERIVED_FROM");
      expect(graphCalls(fetchMock)).toHaveLength(asked);
    });

    test("each toggle carries the line its kind is drawn with, as the legend does", async () => {
      setup();
      renderGraph();
      await screen.findByTestId("node:10");
      const lines = (holder: HTMLElement) => holder.querySelector("svg line")!;
      const legend = within(screen.getByRole("list", { name: "Legend" })).getAllByRole("listitem");
      ["Reference", "Lineage", "Duplicate"].forEach((name, index) => {
        const chip = kind(name).parentElement as HTMLElement;
        expect(lines(chip).getAttribute("style")).toBe(lines(legend[index]).getAttribute("style"));
        expect(lines(chip).getAttribute("stroke-dasharray")).toBe(lines(legend[index]).getAttribute("stroke-dasharray"));
        expect(chip.querySelector("svg polygon") !== null).toBe(name !== "Duplicate");
      });
    });

    test("only linked travels as a parameter, and when it leaves nothing the graph says so", async () => {
      const fetchMock = setup([
        {
          match: /\/api\/v1\/graph\?.*linkedOnly=true/,
          respond: () => jsonResponse(200, graph({ nodes: [], edges: [], total: 0 })),
        },
      ]);
      renderGraph();
      await screen.findByTestId("node:10");
      await userEvent.setup().click(screen.getByRole("switch", { name: "Only linked" }));
      await waitFor(() => expect(lastGraph(fetchMock).get("linkedOnly")).toBe("true"));
      expect(location()).toBe("/graph?linkedOnly=true");
      expect(await screen.findByText("Nothing to show for these filters.")).toBeInTheDocument();
    });

    test("both are remembered", async () => {
      localStorage.setItem("hypatia.viewSettings.graph.linkKinds", JSON.stringify(["DUPLICATES"]));
      localStorage.setItem("hypatia.viewSettings.graph.linkedOnly", "true");
      const fetchMock = setup();
      renderGraph();
      await screen.findByTestId("node:10");
      expect(onKinds()).toEqual(["Duplicate"]);
      expect(screen.getByRole("switch", { name: "Only linked" })).toBeChecked();
      expect(lastGraph(fetchMock).getAll("linkKind")).toEqual(["DUPLICATES"]);
      expect(lastGraph(fetchMock).get("linkedOnly")).toBe("true");
    });

    test("the drawer neither counts them nor clears them", async () => {
      const fetchMock = setup();
      renderGraph("/graph?linkKind=REFERENCES&linkedOnly=true");
      const user = userEvent.setup();
      await screen.findByTestId("node:10");
      const toggle = screen.getByRole("button", { name: /Filters/ });
      expect(toggle).toHaveTextContent(/^Filters$/);
      await user.click(toggle);
      expect(screen.queryByRole("button", { name: "Clear filters" })).not.toBeInTheDocument();

      await user.type(screen.getByRole("textbox", { name: "Name or description" }), "inv");
      await waitFor(() => expect(lastGraph(fetchMock).get("q")).toBe("inv"));
      expect(toggle).toHaveTextContent(/^Filters1$/);
      await user.click(screen.getByRole("button", { name: "Clear filters" }));
      await waitFor(() => expect(lastGraph(fetchMock).has("q")).toBe(false));
      expect(lastGraph(fetchMock).getAll("linkKind")).toEqual(["REFERENCES"]);
      expect(lastGraph(fetchMock).get("linkedOnly")).toBe("true");
      expect(location()).toBe("/graph?linkKind=REFERENCES&linkedOnly=true");
      expect(onKinds()).toEqual(["Reference"]);
      expect(screen.getByRole("switch", { name: "Only linked" })).toBeChecked();
    });

    test("while the graph is focused the kinds apply, only linked does nothing and says why, and the drawer's note is about the drawer", async () => {
      const fetchMock = setup();
      renderGraph("/graph?focusId=10");
      const user = userEvent.setup();
      await screen.findByTestId("node:10");
      await user.click(kind("Duplicate"));
      await waitFor(() => expect(lastGraph(fetchMock).getAll("linkKind")).toEqual(["REFERENCES", "DERIVED_FROM"]));
      expect(lastGraph(fetchMock).get("focusId")).toBe("10");
      const onlyLinked = screen.getByRole("switch", { name: "Only linked" });
      expect(onlyLinked).toHaveAttribute("aria-disabled", "true");
      expect(onlyLinked).toHaveAccessibleDescription("A focused graph shows only what is linked, so this has no effect here.");
      await user.click(onlyLinked);
      expect(onlyLinked).toHaveFocus();
      expect(onlyLinked).not.toBeChecked();
      expect(await screen.findByRole("tooltip")).toHaveTextContent("A focused graph shows only what is linked");
      expect(location()).not.toContain("linkedOnly");
      await user.click(screen.getByRole("button", { name: "Clear focus" }));
      await waitFor(() => expect(screen.getByRole("switch", { name: "Only linked" })).not.toHaveAttribute("aria-disabled"));
      expect(screen.getByRole("switch", { name: "Only linked" })).not.toHaveAccessibleDescription();
      await user.click(screen.getByRole("switch", { name: "Only linked" }));
      await waitFor(() => expect(lastGraph(fetchMock).get("linkedOnly")).toBe("true"));
    });

    test("while the graph is focused the drawer says that its filters do not apply", async () => {
      setup();
      renderGraph("/graph?focusId=10");
      const user = userEvent.setup();
      await screen.findByTestId("node:10");
      await user.click(screen.getByRole("button", { name: /Filters/ }));
      expect(
        screen.getByText("While the graph is focused, the filters in this panel do not apply. The link kinds above the graph still do."),
      ).toBeInTheDocument();
    });
  });

  describe("waiting suggestions", () => {
    test("a remembered filter of the lists is neither offered nor sent: the graph does not take it", async () => {
      for (const view of ["tables", "columns", "graph"]) {
        localStorage.setItem(`hypatia.viewSettings.${view}.filter.waitingSuggestions`, JSON.stringify("yes"));
      }
      const fetchMock = setup();
      renderGraph();
      const user = userEvent.setup();
      await screen.findByTestId("node:10");
      await user.click(screen.getByRole("button", { name: /Filters/ }));
      expect(screen.queryByRole("combobox", { name: "Waiting suggestions" })).not.toBeInTheDocument();
      expect(screen.getByRole("button", { name: /Filters/ })).not.toHaveTextContent("1");
      expect(lastGraph(fetchMock).has("hasWaitingSuggestions")).toBe(false);
      expect(fetchMock.mock.calls.map(([url]) => String(url)).filter((url) => url.includes("hasWaitingSuggestions"))).toEqual([]);
    });
  });

  describe("focus", () => {
    test("the owner filter narrows the request, Without an owner asks for unowned", async () => {
      const fetchMock = setup([{ match: "/api/v1/owners", respond: { status: 200, body: { items: [ownerEntry()] } } }]);
      renderGraph();
      const user = userEvent.setup();
      await screen.findByTestId("node:10");
      await user.click(screen.getByRole("button", { name: /Filters/ }));
      await user.click(screen.getByRole("combobox", { name: "Owner" }));
      await user.click(await screen.findByRole("option", { name: "Payments squad" }));
      await waitFor(() => expect(lastGraph(fetchMock).getAll("owner")).toEqual(["payments"]));
      await user.click(screen.getByRole("combobox", { name: "Owner" }));
      await user.click(await screen.findByRole("option", { name: "Without an owner" }));
      await waitFor(() => expect(lastGraph(fetchMock).get("unowned")).toBe("true"));
      expect(lastGraph(fetchMock).has("owner")).toBe(false);
    });

    test("a focus from the address shows the neighbourhood, with a chip, a depth and no filters", async () => {
      const fetchMock = setup();
      localStorage.setItem("hypatia.viewSettings.graph.filter.q", JSON.stringify("ignored"));
      renderGraph("/graph?focusId=10");
      expect(await screen.findByText("Focus: invoices")).toBeInTheDocument();
      await screen.findByTestId("node:10");
      const params = lastGraph(fetchMock);
      expect(params.get("focusId")).toBe("10");
      expect(params.get("depth")).toBe("1");
      expect(params.get("level")).toBe("TABLE");
      expect(params.has("q")).toBe(false);
      expect(screen.getByTestId("node:10")).toHaveTextContent("Focus");
      // A table can also be looked at through its columns, or through the schema that holds it.
      expect(screen.getByRole("radio", { name: "Columns" })).toBeEnabled();
      expect(screen.getByRole("radio", { name: "Schemas" })).toBeEnabled();
    });

    test("the depth is chosen up to the contract's maximum", async () => {
      const fetchMock = setup();
      renderGraph("/graph?focusId=10");
      const user = userEvent.setup();
      await screen.findByTestId("node:10");
      await user.click(screen.getByRole("combobox", { name: "Depth of the neighbourhood" }));
      expect(screen.getAllByRole("option")).toHaveLength(5);
      await user.click(screen.getByRole("option", { name: "Depth 3" }));
      await waitFor(() => expect(lastGraph(fetchMock).get("depth")).toBe("3"));
    });

    test("the chip clears the focus from the address and the request", async () => {
      const fetchMock = setup();
      renderGraph("/graph?focusId=10");
      const user = userEvent.setup();
      await screen.findByText("Focus: invoices");
      await user.click(screen.getByRole("button", { name: "Clear focus" }));
      await waitFor(() => expect(location()).toBe("/graph"));
      await waitFor(() => expect(lastGraph(fetchMock).has("focusId")).toBe(false));
      expect(screen.queryByText("Focus: invoices")).not.toBeInTheDocument();
    });

    test("a database as the focus is looked at through its schemas or tables", async () => {
      const fetchMock = setup([
        { match: "/api/v1/assets/10", respond: { status: 200, body: assetDetail({ id: 10, kind: "DATABASE", name: "billing" }) } },
      ]);
      renderGraph("/graph?focusId=10");
      await screen.findByText("Focus: billing");
      await waitFor(() => expect(lastGraph(fetchMock).get("level")).toBe("TABLE"));
      expect(screen.getByRole("radio", { name: "Schemas" })).toBeEnabled();
      expect(screen.getByRole("radio", { name: "Columns" })).toBeDisabled();
    });

    test("a focus that cannot be loaded says so and requests no graph", async () => {
      const fetchMock = setup([{ match: "/api/v1/assets/10", respond: { status: 404, body: { title: "Not found", status: 404 } } }]);
      renderGraph("/graph?focusId=10");
      expect(await screen.findByText("The focused asset could not be loaded")).toBeInTheDocument();
      expect(graphCalls(fetchMock)).toHaveLength(0);
    });
  });

  describe("node panel", () => {
    test("clicking a node shows its details with Open and Focus here", async () => {
      const fetchMock = setup([
        { match: "/api/v1/assets/11", respond: { status: 200, body: assetDetail({ id: 11, kind: "TABLE", name: "customers" }) } },
      ]);
      renderGraph();
      const user = userEvent.setup();
      await user.click(await screen.findByTestId("node:11"));
      const panel = screen.getByRole("region", { name: "Details of customers" });
      expect(within(panel).getByText("billing / public · Table")).toBeInTheDocument();
      expect(within(panel).getByRole("link", { name: "Open" })).toHaveAttribute("href", "/assets/11");
      await user.click(within(panel).getByRole("button", { name: "Focus here" }));
      await waitFor(() => expect(location()).toBe("/graph?focusId=11"));
      await waitFor(() => expect(lastGraph(fetchMock).get("focusId")).toBe("11"));
      expect(screen.queryByRole("region", { name: /Details of/ })).not.toBeInTheDocument();
    });

    test("the panel names the owner in effect, or says there is none", async () => {
      setup([
        {
          match: "/api/v1/graph",
          respond: () =>
            jsonResponse(
              200,
              graph({ nodes: [graphNode({ owner: ownerRef({ name: "Payments squad" }) }), graphNode({ id: 11, name: "customers" })] }),
            ),
        },
      ]);
      renderGraph();
      const user = userEvent.setup();
      await user.click(await screen.findByTestId("node:10"));
      expect(within(screen.getByRole("region", { name: "Details of invoices" })).getByText("Owner: Payments squad")).toBeInTheDocument();
      await user.click(screen.getByRole("button", { name: "Close details" }));
      await user.click(screen.getByTestId("node:11"));
      expect(within(screen.getByRole("region", { name: "Details of customers" })).getByText("No owner")).toBeInTheDocument();
    });

    test("closing it, or clicking the canvas, hides it", async () => {
      setup();
      renderGraph();
      const user = userEvent.setup();
      await user.click(await screen.findByTestId("node:10"));
      await user.click(screen.getByRole("button", { name: "Close details" }));
      expect(screen.queryByRole("region", { name: /Details of/ })).not.toBeInTheDocument();
      await user.click(screen.getByTestId("node:10"));
      await user.click(screen.getByTestId("pane"));
      expect(screen.queryByRole("region", { name: /Details of/ })).not.toBeInTheDocument();
    });

    test("the focused node's panel offers no Focus here", async () => {
      setup();
      renderGraph("/graph?focusId=10");
      await userEvent.setup().click(await screen.findByTestId("node:10"));
      expect(screen.getByRole("button", { name: "Focus here" })).toBeDisabled();
    });
  });

  describe("query", () => {
    test("a query in the address narrows the graph and fills the bar", async () => {
      const fetchMock = setup();
      renderGraph(`/graph?query=${encodeURIComponent("MATCH (t:Table) RETURN t")}`);
      await screen.findByTestId("node:10");
      expect(lastGraph(fetchMock).get("query")).toBe("MATCH (t:Table) RETURN t");
      expect(screen.getByRole("textbox", { name: "Catalog query" })).toHaveValue("MATCH (t:Table) RETURN t");
      expect(screen.getByText("Applied")).toBeInTheDocument();
    });

    test("running puts the query in the address, clearing takes it out", async () => {
      const fetchMock = setup();
      renderGraph();
      const user = userEvent.setup();
      await screen.findByTestId("node:10");
      await user.click(screen.getByRole("button", { name: /^Query/ }));
      await user.type(screen.getByRole("textbox", { name: "Catalog query" }), "MATCH (t) RETURN t");
      await user.click(screen.getByRole("button", { name: "Run" }));
      await waitFor(() => expect(new URLSearchParams(location()?.split("?")[1]).get("query")).toBe("MATCH (t) RETURN t"));
      await waitFor(() => expect(lastGraph(fetchMock).get("query")).toBe("MATCH (t) RETURN t"));

      await user.click(screen.getByRole("button", { name: "Clear" }));
      await waitFor(() => expect(location()).toBe("/graph"));
      await waitFor(() => expect(lastGraph(fetchMock).has("query")).toBe(false));
      expect(screen.getByRole("textbox", { name: "Catalog query" })).toHaveValue("");
    });

    test("a refused query shows its diagnostics in the editor and below it", async () => {
      setup([
        {
          match: "/api/v1/graph",
          respond: {
            status: 400,
            body: { title: "Bad", status: 400, diagnostics: [{ code: "UNKNOWN_LABEL", message: "Unknown label Tabel", line: 1, column: 10 }] },
          },
        },
      ]);
      renderGraph(`/graph?query=${encodeURIComponent("MATCH (t:Tabel) RETURN t")}`);
      expect(await screen.findByText("The query was refused")).toBeInTheDocument();
      expect(screen.getByRole("list", { name: "Diagnostics" })).toHaveTextContent("Unknown label Tabel");
      expect(screen.getByRole("textbox", { name: "Catalog query" })).toHaveAttribute("data-diagnostics", "1");
      expect(screen.queryByTestId("flow")).not.toBeInTheDocument();
    });
  });

  describe("states", () => {
    test("a truncated answer says how many of how many are shown", async () => {
      setup([{ match: "/api/v1/graph", respond: () => jsonResponse(200, graph({ total: 812, truncated: true })) }]);
      renderGraph();
      expect(await screen.findByText("Showing 2 of 812 nodes, the ones with the most links. Narrow the filters to see the rest.")).toBeInTheDocument();
    });

    test("a truncated answer counts with the language's grouping", async () => {
      setup([{ match: "/api/v1/graph", respond: () => jsonResponse(200, graph({ total: 12345, truncated: true })) }]);
      renderGraph();
      expect(await screen.findByText("Showing 2 of 12,345 nodes, the ones with the most links. Narrow the filters to see the rest.")).toBeInTheDocument();
    });

    test("while the next graph loads the previous one stays, dimmed and marked busy", async () => {
      const pending: Array<(response: Response) => void> = [];
      let calls = 0;
      setup([
        {
          match: "/api/v1/graph",
          respond: () => {
            calls += 1;
            return calls === 1 ? jsonResponse(200, graph()) : new Promise<Response>((resolve) => pending.push(resolve));
          },
        },
      ]);
      renderGraph();
      const canvas = (await screen.findByTestId("flow")).closest("[aria-busy]") as HTMLElement;
      expect(canvas).toHaveAttribute("aria-busy", "false");
      expect(screen.queryByRole("status", { name: "Loading…" })).not.toBeInTheDocument();

      await userEvent.setup().click(within(screen.getByRole("radiogroup", { name: "Level" })).getByText("Schemas"));
      await waitFor(() => expect(canvas).toHaveAttribute("aria-busy", "true"));
      expect(canvas).toHaveStyle({ opacity: "0.5" });
      expect(within(canvas).getByRole("status", { name: "Loading…" })).toBeInTheDocument();
      expect(screen.getByTestId("node:10")).toBeInTheDocument();

      pending.forEach((release) => release(jsonResponse(200, graph({ level: "SCHEMA" }))));
      await waitFor(() => expect(screen.getByTestId("flow").closest("[aria-busy]")).toHaveAttribute("aria-busy", "false"));
      expect(screen.queryByRole("status", { name: "Loading…" })).not.toBeInTheDocument();
    });

    test("nothing to show", async () => {
      setup([{ match: "/api/v1/graph", respond: () => jsonResponse(200, graph({ nodes: [], edges: [], total: 0 })) }]);
      renderGraph();
      expect(await screen.findByText("Nothing to show for these filters.")).toBeInTheDocument();
    });

    test("loading, then a failure with its status", async () => {
      setup([{ match: "/api/v1/graph", respond: { status: 500, body: { title: "Boom", status: 500 } } }]);
      renderGraph();
      expect(screen.getByRole("status", { name: "Loading…" })).toBeInTheDocument();
      expect(await screen.findByText("Load failed (500)")).toBeInTheDocument();
      expect(screen.getByText("The graph could not be loaded")).toBeInTheDocument();
    });

    test("a graph above the gate asks before laying out, and can fall back to schemas", async () => {
      const many = Array.from({ length: 301 }, (_, i) => graphNode({ id: 1000 + i, name: `t${i}` }));
      const fetchMock = setup([{ match: "/api/v1/graph", respond: () => jsonResponse(200, graph({ nodes: many, edges: [], total: 301 })) }]);
      renderGraph();
      const gate = await screen.findByRole("region", { name: "Large graph" });
      expect(within(gate).getByText("Nodes: 301, relations: 0.", { exact: false })).toBeInTheDocument();
      expect(screen.queryByTestId("flow")).not.toBeInTheDocument();
      await userEvent.setup().click(within(gate).getByRole("button", { name: "Show top level" }));
      await waitFor(() => expect(lastGraph(fetchMock).get("level")).toBe("SCHEMA"));
    });

    test("showing everything lays out and draws the large graph virtualized", async () => {
      const many = Array.from({ length: 301 }, (_, i) => graphNode({ id: 1000 + i, name: `t${i}` }));
      setup([{ match: "/api/v1/graph", respond: () => jsonResponse(200, graph({ nodes: many, edges: [], total: 301 })) }]);
      renderGraph();
      const user = userEvent.setup();
      await user.click(await screen.findByRole("button", { name: "Show everything" }));
      const flow = await screen.findByTestId("flow", undefined, { timeout: 10_000 });
      expect(flow).toHaveAttribute("data-virtualized", "true");
      expect(flow).toHaveAttribute("data-drawn-nodes", "301");
    }, 20_000);
  });
});

describe("saved filters of the graph", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
    localStorage.setItem("hypatia.auth.userId", "1");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("keep the focus and the query, never ask about waiting suggestions, and another level reads as modified", async () => {
    // Neither a remembered value nor one that was stored under the name of the lists' filter.
    localStorage.setItem("hypatia.viewSettings.graph.filter.waitingSuggestions", '"yes"');
    const saved = savedFilter({
      name: "Invoices",
      view: "GRAPH",
      params: filterParams("focusId=10&query=MATCH%20(t%3ATable)%20RETURN%20t&level=TABLE&depth=2&hasWaitingSuggestions=true"),
    });
    localStorage.setItem("hypatia.viewSettings.graph.depth", "3");
    localStorage.setItem("hypatia.viewSettings.graph.filter.q", '"mine"');
    const remembered = () => Object.fromEntries(Object.entries(localStorage).filter(([key]) => key.startsWith("hypatia.viewSettings.")));
    const user = userEvent.setup();
    const fetchMock = setup(savedFilterRoutes([saved]));
    renderGraph();
    const picker = screen.getByRole("combobox", { name: "Saved filters" });
    await waitFor(() => expect(picker).toBeEnabled());
    // No query yet, so its section is closed.
    expect(screen.queryByRole("textbox", { name: "Catalog query" })).not.toBeInTheDocument();
    const before = remembered();
    await user.click(picker);
    await user.click(await screen.findByRole("option", { name: "Invoices" }));
    await waitFor(() => expect(lastGraph(fetchMock).get("focusId")).toBe("10"));
    expect(lastGraph(fetchMock).get("depth")).toBe("2");
    expect(lastGraph(fetchMock).get("query")).toBe("MATCH (t:Table) RETURN t");
    expect(graphCalls(fetchMock).some((url) => url.includes("WaitingSuggestions"))).toBe(false);
    expect(location()).not.toContain("WaitingSuggestions");
    expect(screen.queryByText("Modified")).not.toBeInTheDocument();
    // The query it holds is shown, not hidden behind the toggle, and nothing remembered was written by opening it.
    expect(screen.getByRole("textbox", { name: "Catalog query" })).toHaveValue("MATCH (t:Table) RETURN t");
    expect(remembered()).toEqual(before);

    await user.click(screen.getByRole("radio", { name: "Columns" }));
    expect(await screen.findByText("Modified")).toBeInTheDocument();
    expect(picker).toHaveValue("Invoices");
  });
});
