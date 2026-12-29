import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import Tables from "./Tables";
import { asset, inheritedOwner, ownerEntry, ownerRef, page } from "../test/assetFixtures";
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
    { match: "/api/v1/owners", respond: { status: 200, body: { items: owners } } },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}

const owners = [ownerEntry(), ownerEntry({ id: 4, key: "retail", name: "Retail tribe" })];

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

  test("the owner column shows an own owner as text, an inherited one outlined with where it is set, and a dash for none", async () => {
    setup([], [
      asset({ id: 10, name: "invoices", owner: ownerRef({ name: "Payments squad" }), inheritedOwner: inheritedOwner({}, { name: "Platform" }) }),
      asset({ id: 11, name: "customers", inheritedOwner: inheritedOwner({}, { id: 4, name: "Retail tribe" }) }),
      asset({ id: 12, name: "orders" }),
      asset({
        id: 13,
        name: "payments",
        toadieOwner: { owner: ownerRef({ id: 6, name: "Ledger team" }), team: { identifier: "ledger", title: "Ledger" } },
        inheritedOwner: inheritedOwner({}, { name: "Platform" }),
      }),
    ]);
    renderWithProviders(<Tables />, { route: "/tables" });
    await screen.findByText("invoices");
    const table = screen.getByRole("table", { name: "Tables" });
    expect(within(table).getByRole("columnheader", { name: "Owner" })).toBeInTheDocument();
    const own = within(table).getByText("invoices").closest("tr")!;
    expect(within(own).getByText("Payments squad")).toBeInTheDocument();
    expect(within(own).queryByText("Platform")).not.toBeInTheDocument();
    expect(within(own).queryByText(/Inherited from/)).not.toBeInTheDocument();
    const inherited = within(table).getByText("customers").closest("tr")!;
    expect(within(inherited).getByText("Retail tribe").closest(".mantine-Badge-root")).not.toHaveAttribute("tabindex");
    expect(within(inherited).getByText("(Inherited from schema billing)")).toBeInTheDocument();
    const none = within(table).getByText("orders").closest("tr")!;
    expect(within(none).getAllByText("—").length).toBeGreaterThan(0);
    // What Toadie gives the table itself counts before what is above, and is the table's own: plain text.
    const given = within(table).getByText("payments").closest("tr")!;
    expect(within(given).getByText("Ledger team").closest(".mantine-Badge-root")).toBeNull();
    expect(within(given).queryByText("Platform")).not.toBeInTheDocument();
    expect(within(given).queryByText(/Inherited from/)).not.toBeInTheDocument();
  });

  test("the owner filter sends the key, Without an owner sends unowned, and Clear filters forgets either", async () => {
    const user = userEvent.setup();
    const fetchMock = setup();
    renderWithProviders(<Tables />, { route: "/tables" });
    await screen.findByText("invoices");
    await user.click(screen.getByRole("button", { name: /Filters/ }));
    const combobox = screen.getByRole("combobox", { name: "Owner" });
    await user.click(combobox);
    expect(screen.getAllByRole("option").map((option) => option.textContent)).toEqual([
      "Without an owner",
      "Payments squad",
      "Retail tribe",
    ]);
    await user.click(screen.getByRole("option", { name: "Retail tribe" }));
    await waitFor(() => expect(lastAssetCall(fetchMock).getAll("owner")).toEqual(["retail"]));
    expect(lastAssetCall(fetchMock).has("unowned")).toBe(false);
    expect(screen.getByRole("button", { name: /Filters/ })).toHaveTextContent("1");

    await user.click(combobox);
    await user.click(await screen.findByRole("option", { name: "Without an owner" }));
    await waitFor(() => expect(lastAssetCall(fetchMock).get("unowned")).toBe("true"));
    expect(lastAssetCall(fetchMock).has("owner")).toBe(false);
    expect(localStorage.getItem("hypatia.viewSettings.tables.filter.owner")).toBe('"_none"');

    await user.click(screen.getByRole("button", { name: "Clear filters" }));
    await waitFor(() => expect(lastAssetCall(fetchMock).has("unowned")).toBe(false));
    expect(lastAssetCall(fetchMock).has("owner")).toBe(false);
    expect(combobox).toHaveValue("");
  });

  test("a remembered owner that is no longer in the list is still shown by its key, and clearing it clears the filter", async () => {
    localStorage.setItem("hypatia.viewSettings.tables.filter.owner", JSON.stringify("gone-team"));
    localStorage.setItem("hypatia.viewSettings.tables.filtersOpen", "true");
    const user = userEvent.setup();
    const fetchMock = setup();
    renderWithProviders(<Tables />, { route: "/tables" });
    await screen.findByText("invoices");
    const combobox = screen.getByRole("combobox", { name: "Owner" });
    expect(combobox).toHaveValue("gone-team");
    expect(lastAssetCall(fetchMock).getAll("owner")).toEqual(["gone-team"]);
    expect(screen.getByRole("button", { name: /Filters/ })).toHaveTextContent("1");

    await user.click(screen.getByRole("button", { name: "Clear filters" }));
    await waitFor(() => expect(lastAssetCall(fetchMock).has("owner")).toBe(false));
    expect(combobox).toHaveValue("");
  });

  test("a remembered owner that is not a key is ignored", async () => {
    localStorage.setItem("hypatia.viewSettings.tables.filter.owner", JSON.stringify(7));
    const fetchMock = setup();
    renderWithProviders(<Tables />, { route: "/tables" });
    await screen.findByText("invoices");
    expect(lastAssetCall(fetchMock).has("owner")).toBe(false);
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

  test("Set the owner posts the owner's id, and No owner of its own posts clearOwner", async () => {
    const user = userEvent.setup();
    const fetchMock = setup([
      { method: "POST", match: "/api/v1/assets/metadata", respond: { status: 200, body: { changed: 1, unchanged: 0 } } },
    ]);
    renderWithProviders(<Tables />, { route: "/tables" });
    await screen.findByText("invoices");
    const posted = () => fetchMock.mock.calls.filter(([, init]) => init?.method === "POST").map(([, init]) => JSON.parse(String(init?.body)));

    await user.click(screen.getByRole("checkbox", { name: "Select invoices" }));
    await user.click(screen.getByRole("button", { name: "Set the owner" }));
    let dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByRole("button", { name: "Apply" })).toBeDisabled();
    await user.click(within(dialog).getByRole("combobox", { name: "Owner" }));
    expect(screen.getAllByRole("option").map((option) => option.textContent)).toEqual([
      "No owner of its own",
      "Payments squad",
      "Retail tribe",
    ]);
    await user.click(screen.getByRole("option", { name: "Retail tribe" }));
    await user.click(within(dialog).getByRole("button", { name: "Apply" }));
    await waitFor(() => expect(screen.queryByText("1 selected")).not.toBeInTheDocument());
    expect(posted()).toEqual([{ assetIds: [10], ownerId: 4 }]);

    await user.click(screen.getByRole("checkbox", { name: "Select customers" }));
    await user.click(screen.getByRole("button", { name: "Set the owner" }));
    dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("combobox", { name: "Owner" }));
    await user.click(await screen.findByRole("option", { name: "No owner of its own" }));
    await user.click(within(dialog).getByRole("button", { name: "Apply" }));
    await waitFor(() => expect(posted()).toHaveLength(2));
    expect(posted()[1]).toEqual({ assetIds: [11], clearOwner: true });
  });

  test("the owner action waits for the list of owners and says when it cannot be read", async () => {
    const user = userEvent.setup();
    setup([{ match: "/api/v1/owners", respond: { status: 500, body: { title: "x" } } }]);
    renderWithProviders(<Tables />, { route: "/tables" });
    await screen.findByText("invoices");
    await user.click(screen.getByRole("checkbox", { name: "Select invoices" }));
    await user.click(screen.getByRole("button", { name: "Set the owner" }));
    const dialog = await screen.findByRole("dialog");
    expect(await within(dialog).findByText("The owners could not be loaded")).toBeInTheDocument();
    expect(within(dialog).getByRole("combobox", { name: "Owner" })).toBeDisabled();
    expect(within(dialog).getByRole("button", { name: "Apply" })).toBeDisabled();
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
  describe("waiting suggestions", () => {
    const counts = (items: Array<{ assetId: number; pending: number }>): MockRoute => ({
      match: "/api/v1/suggestions/counts",
      respond: { status: 200, body: { items } },
    });
    const countCalls = (fetchMock: ReturnType<typeof setup>) =>
      fetchMock.mock.calls.map(([url]) => String(url)).filter((url) => url.startsWith("/api/v1/suggestions/counts"));

    test("a table with suggestions waiting says how many, once, and a table with none says nothing", async () => {
      const fetchMock = setup([counts([{ assetId: 10, pending: 3 }, { assetId: 11, pending: 0 }])]);
      renderWithProviders(<Tables />, { route: "/tables" });
      await screen.findByText("invoices");
      const table = screen.getByRole("table", { name: "Tables" });
      const row = within(table).getByText("invoices").closest("tr")!;
      expect(await within(row).findByRole("link", { name: /^3 suggested/ })).toBeInTheDocument();
      expect(within(table).getAllByText(/suggested/)).toHaveLength(1);
      expect(within(within(table).getByText("customers").closest("tr")!).queryByText(/suggested/)).not.toBeInTheDocument();
      expect(countCalls(fetchMock)).toEqual(["/api/v1/suggestions/counts?assetId=10&assetId=11"]);
    });

    test("the badge leads to the suggestions of that table by an address of its own, and shows no content", async () => {
      localStorage.setItem("hypatia.viewSettings.suggestions.filter.kind", JSON.stringify("LINK"));
      localStorage.setItem("hypatia.viewSettings.suggestions.filter.status", JSON.stringify("REJECTED"));
      const user = userEvent.setup();
      setup([counts([{ assetId: 10, pending: 3 }])]);
      renderWithProviders(<Tables />, { route: "/tables" });
      const link = await screen.findByRole("link", { name: /^3 suggested/ });
      // The id only (a name is the API's to say), so the link works in a new tab; what is remembered there is not touched.
      expect(link).toHaveAttribute("href", "/suggestions?tableId=10");
      expect(link).toHaveAccessibleName("3 suggested to review, about invoices");
      await user.click(link);
      expect(localStorage.getItem("hypatia.viewSettings.suggestions.filter.kind")).toBe(JSON.stringify("LINK"));
      expect(localStorage.getItem("hypatia.viewSettings.suggestions.filter.status")).toBe(JSON.stringify("REJECTED"));
      expect(localStorage.getItem("hypatia.viewSettings.suggestions.filter.table")).toBeNull();
    });

    test("a failed count shows no badge and leaves the list alone, with no error", async () => {
      setup([{ match: "/api/v1/suggestions/counts", respond: { status: 500, body: { title: "x" } } }]);
      renderWithProviders(<Tables />, { route: "/tables" });
      expect(await screen.findByText("invoices")).toBeInTheDocument();
      await waitFor(() => expect(screen.queryByText(/suggested/)).not.toBeInTheDocument());
      expect(screen.queryByText(/Load failed/)).not.toBeInTheDocument();
    });

    test("the filter asks for the tables with something waiting, counts in Filters and is forgotten by Clear filters", async () => {
      const user = userEvent.setup();
      const fetchMock = setup([counts([])]);
      renderWithProviders(<Tables />, { route: "/tables" });
      await screen.findByText("invoices");
      expect(lastAssetCall(fetchMock).has("hasWaitingSuggestions")).toBe(false);
      await user.click(screen.getByRole("button", { name: /Filters/ }));
      await user.click(screen.getByRole("combobox", { name: "Waiting suggestions" }));
      await user.click(await screen.findByRole("option", { name: "Has some" }));
      await waitFor(() => expect(lastAssetCall(fetchMock).get("hasWaitingSuggestions")).toBe("true"));
      expect(screen.getByRole("button", { name: /Filters/ })).toHaveTextContent("1");

      await user.click(screen.getByRole("combobox", { name: "Waiting suggestions" }));
      await user.click(await screen.findByRole("option", { name: "Has none" }));
      await waitFor(() => expect(lastAssetCall(fetchMock).get("hasWaitingSuggestions")).toBe("false"));

      await user.click(screen.getByRole("button", { name: "Clear filters" }));
      await waitFor(() => expect(lastAssetCall(fetchMock).has("hasWaitingSuggestions")).toBe(false));
      expect(screen.getByRole("combobox", { name: "Waiting suggestions" })).toHaveValue("");
    });

    test("an empty answer of the filter says that nothing matches", async () => {
      localStorage.setItem("hypatia.viewSettings.tables.filter.waitingSuggestions", JSON.stringify("yes"));
      setup([], []);
      renderWithProviders(<Tables />, { route: "/tables" });
      expect(await screen.findByText("No tables match these filters.")).toBeInTheDocument();
    });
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
