import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import Tables from "./Tables";
import { asset, page } from "../test/assetFixtures";
import { classification, classificationRef, database } from "../test/databaseFixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { renderWithProviders } from "../test/render";

const gdpr = classificationRef();
const invoices = asset({ id: 10, name: "invoices", classifications: [gdpr], description: "All invoices sent to customers" });
const customers = asset({
  id: 11,
  name: "customers",
  path: "billing.public.customers",
  state: "REMOVED",
  inheritedClassifications: [classificationRef({ id: 2, key: "pci", name: "PCI DSS", color: "red" })],
  columnClassifications: [],
  childCount: 8,
  rowEstimate: null,
});

function setup(extra: MockRoute[] = [], items = [invoices, customers]) {
  const fetchMock = mockFetch([
    ...extra,
    { match: "/api/v1/assets", respond: () => jsonResponse(200, page(items)) },
    { match: "/api/v1/databases", respond: { status: 200, body: page([]) } },
    { match: "/api/v1/classifications", respond: { status: 200, body: { items: [classification(), classification({ id: 2, key: "pci", name: "PCI DSS" })] } } },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}

const assetCalls = (fetchMock: ReturnType<typeof setup>) =>
  fetchMock.mock.calls.map(([url]) => String(url)).filter((url) => url.startsWith("/api/v1/assets?"));
const lastAssetCall = (fetchMock: ReturnType<typeof setup>) => new URL(assetCalls(fetchMock).at(-1) ?? "", "http://x").searchParams;

describe("Tables page", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  test("lists tables with place, type, counts, classifications and a one-line description", async () => {
    const fetchMock = setup();
    renderWithProviders(<Tables />, { route: "/tables" });
    await screen.findByText("invoices");
    const table = screen.getByRole("table", { name: "Tables" });
    const row = within(table).getByText("invoices").closest("tr")!;
    expect(within(row).getByText("billing / public")).toBeInTheDocument();
    expect(within(row).getByText("GDPR")).toBeInTheDocument();
    expect(within(row).getByText("12,000")).toBeInTheDocument();
    expect(within(row).getByText("All invoices sent to customers")).toBeInTheDocument();
    expect(within(row).getByRole("link", { name: "invoices" })).toHaveAttribute("href", "/assets/10");
    const params = lastAssetCall(fetchMock);
    expect(params.get("kind")).toBe("TABLE");
    expect(params.get("sort")).toBe("path");
    expect(params.get("state")).toBeNull();
  });

  test("a removed table reads gray with the removed label, and an inherited classification is outlined", async () => {
    setup();
    renderWithProviders(<Tables />, { route: "/tables" });
    const row = (await screen.findByText("customers")).closest("tr")!;
    expect(within(row).getByText("Gone from the database")).toBeInTheDocument();
    expect(within(row).getByText("PCI DSS")).toBeInTheDocument();
  });

  test("an inherited classification is no tab stop of its row, and why it is outlined is text for a screen reader", async () => {
    const user = userEvent.setup();
    setup();
    renderWithProviders(<Tables />, { route: "/tables" });
    const row = (await screen.findByText("customers")).closest("tr")!;
    expect(within(row).getByText("PCI DSS").closest(".mantine-Badge-root")).not.toHaveAttribute("tabindex");
    expect(within(row).getByText("(Inherited from a level above)")).toBeInTheDocument();
    // Tabbing through the page reaches the row's own link and goes on past the badge, and never stops on the badge.
    const link = within(row).getByRole("link", { name: "customers" });
    const badge = within(row).getByText("PCI DSS").closest(".mantine-Badge-root");
    const visited: Element[] = [];
    for (let stop = 0; stop < 60 && !visited.includes(link); stop += 1) {
      await user.tab();
      if (document.activeElement) visited.push(document.activeElement);
    }
    expect(visited).toContain(link);
    await user.tab();
    const after = document.activeElement!;
    expect(after).not.toBe(link);
    expect(after).not.toBe(badge);
    expect(link.compareDocumentPosition(after) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    expect(visited).not.toContain(badge);
  });

  test("shows a spinner first, then the empty state when nothing matches", async () => {
    setup([], []);
    renderWithProviders(<Tables />, { route: "/tables" });
    expect(screen.getByRole("status")).toBeInTheDocument();
    expect(await screen.findByText("No active tables.")).toBeInTheDocument();
  });

  test("with a filter set, an empty list says that nothing matches it, not that there are no tables yet", async () => {
    localStorage.setItem("hypatia.viewSettings.tables.filter.q", JSON.stringify("zed"));
    setup([], []);
    renderWithProviders(<Tables />, { route: "/tables" });
    expect(await screen.findByText("No tables match these filters.")).toBeInTheDocument();
    expect(screen.queryByText("No active tables.")).not.toBeInTheDocument();
  });

  test("a list of removed tables only is a filter too", async () => {
    localStorage.setItem("hypatia.viewSettings.tables.filter.state", JSON.stringify("REMOVED"));
    setup([], []);
    renderWithProviders(<Tables />, { route: "/tables" });
    expect(await screen.findByText("No tables match these filters.")).toBeInTheDocument();
  });

  test("a failed load shows the status in a red alert and no empty state", async () => {
    vi.stubGlobal(
      "fetch",
      mockFetch([{ match: "/api/v1/assets", respond: { status: 500, body: { title: "x" } } }, { match: "/api/v1/databases", respond: { status: 200, body: page([]) } }, { match: "/api/v1/classifications", respond: { status: 200, body: { items: [] } } }]),
    );
    renderWithProviders(<Tables />, { route: "/tables" });
    expect(await screen.findByText("Load failed (500)")).toBeInTheDocument();
    expect(screen.queryByText("No active tables.")).not.toBeInTheDocument();
    expect(screen.queryByText("No tables match these filters.")).not.toBeInTheDocument();
  });

  test("clicking a header sorts by it, and again reverses", async () => {
    const user = userEvent.setup();
    const fetchMock = setup();
    renderWithProviders(<Tables />, { route: "/tables" });
    await screen.findByText("invoices");
    await user.click(screen.getByRole("button", { name: /^Name/ }));
    await waitFor(() => expect(lastAssetCall(fetchMock).get("sort")).toBe("name"));
    await user.click(screen.getByRole("button", { name: /^Name/ }));
    await waitFor(() => expect(lastAssetCall(fetchMock).get("sort")).toBe("-name"));
  });

  test("the removed filter asks for removed assets only", async () => {
    const user = userEvent.setup();
    const fetchMock = setup();
    renderWithProviders(<Tables />, { route: "/tables" });
    await screen.findByText("invoices");
    await user.click(screen.getByRole("button", { name: /Filters/ }));
    await user.click(screen.getByRole("combobox", { name: "Presence" }));
    await user.click(await screen.findByRole("option", { name: "Gone from the database" }));
    await waitFor(() => expect(lastAssetCall(fetchMock).get("state")).toBe("REMOVED"));
  });

  test("the text filter is sent as q", async () => {
    const user = userEvent.setup();
    const fetchMock = setup();
    renderWithProviders(<Tables />, { route: "/tables" });
    await screen.findByText("invoices");
    await user.click(screen.getByRole("button", { name: /Filters/ }));
    await user.type(screen.getByRole("textbox", { name: "Name or description" }), "inv");
    await waitFor(() => expect(lastAssetCall(fetchMock).get("q")).toBe("inv"), { timeout: 2000 });
  });

  test("every filter of the panel is sent, a database narrows the schemas, and Clear filters forgets them all", async () => {
    const user = userEvent.setup();
    const fetchMock = setup(
      [
        { match: "/api/v1/databases", respond: { status: 200, body: page([database()]) } },
        { match: /\/api\/v1\/assets\?.*kind=SCHEMA/, respond: { status: 200, body: page([asset({ id: 5, kind: "SCHEMA", name: "public" })]) } },
      ],
    );
    renderWithProviders(<Tables />, { route: "/tables" });
    await screen.findByText("invoices");
    await user.click(screen.getByRole("button", { name: /Filters/ }));
    const pick = async (combobox: string, option: string) => {
      await user.click(screen.getByRole("combobox", { name: combobox }));
      await user.click(await screen.findByRole("option", { name: option }));
    };
    await pick("Database", "billing");
    await waitFor(() => expect(lastAssetCall(fetchMock).get("databaseId")).toBe("1"));
    await pick("Schema", "public");
    await waitFor(() => expect(lastAssetCall(fetchMock).get("schemaId")).toBe("5"));
    await pick("Origin", "Manual input");
    await waitFor(() => expect(lastAssetCall(fetchMock).get("origin")).toBe("MANUAL_INPUT"));
    await pick("Description", "Has one");
    await waitFor(() => expect(lastAssetCall(fetchMock).get("described")).toBe("true"));
    await pick("Table type", "View");
    await waitFor(() => expect(lastAssetCall(fetchMock).get("tableType")).toBe("VIEW"));
    await pick("Classified", "Not classified");
    await waitFor(() => expect(lastAssetCall(fetchMock).get("unclassified")).toBe("true"));
    expect(screen.getByRole("combobox", { name: "Classification" })).toBeDisabled();

    await user.click(screen.getByRole("button", { name: "Clear filters" }));
    await waitFor(() => expect(lastAssetCall(fetchMock).has("databaseId")).toBe(false));
    for (const name of ["origin", "described", "tableType", "unclassified", "schemaId"]) {
      expect(lastAssetCall(fetchMock).has(name)).toBe(false);
    }
  });

  test("choosing classifications filters by their keys", async () => {
    const user = userEvent.setup();
    const fetchMock = setup();
    renderWithProviders(<Tables />, { route: "/tables" });
    await screen.findByText("invoices");
    await user.click(screen.getByRole("button", { name: /Filters/ }));
    await user.click(screen.getByRole("combobox", { name: "Classification" }));
    await user.click(await screen.findByRole("option", { name: "PCI DSS" }));
    await waitFor(() => expect(lastAssetCall(fetchMock).getAll("classification")).toEqual(["pci"]));
  });

  test("selecting rows shows the count; a bulk add posts the ids and clears the selection", async () => {
    const user = userEvent.setup();
    const fetchMock = setup([
      { method: "POST", match: "/api/v1/assets/metadata", respond: { status: 200, body: { changed: 2, unchanged: 0 } } },
    ]);
    renderWithProviders(<Tables />, { route: "/tables" });
    await screen.findByText("invoices");
    await user.click(screen.getByRole("checkbox", { name: "Select all rows on this page" }));
    expect(screen.getByText("2 selected")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Add classifications" }));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getAllByLabelText("Classifications")[0]);
    await user.click(await screen.findByRole("option", { name: "PCI DSS" }));
    await user.click(within(dialog).getByRole("button", { name: "Apply" }));
    await waitFor(() => expect(screen.queryByText("2 selected")).not.toBeInTheDocument());
    const post = fetchMock.mock.calls.find(([, init]) => init?.method === "POST");
    expect(JSON.parse(String(post?.[1]?.body))).toEqual({ assetIds: [10, 11], addClassificationIds: [2] });
  });

  test("a failed bulk change keeps the selection and says why", async () => {
    const user = userEvent.setup();
    setup([{ method: "POST", match: "/api/v1/assets/metadata", respond: { status: 404, body: { title: "gone" } } }]);
    renderWithProviders(<Tables />, { route: "/tables" });
    await screen.findByText("invoices");
    await user.click(screen.getByRole("checkbox", { name: "Select invoices" }));
    await user.click(screen.getByRole("button", { name: "Set origin" }));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("combobox", { name: "Data origin" }));
    await user.click(await screen.findByRole("option", { name: "Manual input" }));
    await user.click(within(dialog).getByRole("button", { name: "Apply" }));
    expect(await within(dialog).findByText(/no longer exists/)).toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    expect(screen.getByText("1 selected")).toBeInTheDocument();
  });
  describe("an empty list says what its answer was asked with, not what the filter box holds now", () => {
    function serveByText(answer: (q: string | null) => Response | Promise<Response>) {
      const fetchMock = mockFetch([
        { match: "/api/v1/assets", respond: (url) => answer(new URL(url, "http://x").searchParams.get("q")) },
        { match: "/api/v1/databases", respond: { status: 200, body: page([]) } },
        { match: "/api/v1/classifications", respond: { status: 200, body: { items: [] } } },
      ]);
      vi.stubGlobal("fetch", fetchMock);
      return fetchMock;
    }
    const asked = (fetchMock: ReturnType<typeof serveByText>) =>
      fetchMock.mock.calls.map(([url]) => new URL(String(url), "http://x")).filter((url) => url.pathname === "/api/v1/assets").map((url) => url.searchParams.get("q"));

    test("a filter just cleared: the empty answer of the filter stays 'nothing matches' until the unfiltered one is there", async () => {
      localStorage.setItem("hypatia.viewSettings.tables.filter.q", JSON.stringify("zed"));
      localStorage.setItem("hypatia.viewSettings.tables.filtersOpen", "true");
      let release!: () => void;
      const unfiltered = new Promise<Response>((resolve) => {
        release = () => resolve(jsonResponse(200, page([])));
      });
      const fetchMock = serveByText((q) => (q === "zed" ? jsonResponse(200, page([])) : unfiltered));
      const user = userEvent.setup();
      renderWithProviders(<Tables />, { route: "/tables" });
      expect(await screen.findByText("No tables match these filters.")).toBeInTheDocument();

      await user.click(screen.getByRole("button", { name: "Clear text filter" }));
      expect(screen.queryByText("No active tables.")).not.toBeInTheDocument();
      await waitFor(() => expect(asked(fetchMock)).toContain(null));
      expect(screen.getByText("No tables match these filters.")).toBeInTheDocument();

      release();
      expect(await screen.findByText("No active tables.")).toBeInTheDocument();
    });

    test("a filter just typed: the empty answer of no filter stays as it was until the filtered one is there", async () => {
      localStorage.setItem("hypatia.viewSettings.tables.filtersOpen", "true");
      let release!: () => void;
      const filtered = new Promise<Response>((resolve) => {
        release = () => resolve(jsonResponse(200, page([])));
      });
      const fetchMock = serveByText((q) => (q === "zed" ? filtered : jsonResponse(200, page([]))));
      const user = userEvent.setup();
      renderWithProviders(<Tables />, { route: "/tables" });
      expect(await screen.findByText("No active tables.")).toBeInTheDocument();

      await user.type(screen.getByRole("textbox", { name: "Name or description" }), "zed");
      expect(screen.queryByText("No tables match these filters.")).not.toBeInTheDocument();
      await waitFor(() => expect(asked(fetchMock)).toContain("zed"));
      expect(screen.getByText("No active tables.")).toBeInTheDocument();

      release();
      expect(await screen.findByText("No tables match these filters.")).toBeInTheDocument();
    });
  });
});
