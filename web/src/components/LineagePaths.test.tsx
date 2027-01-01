import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import { useLocation } from "react-router-dom";
import Lineage from "../pages/Lineage";
import type { LineagePaths } from "../api/lineage";
import { asset, column, link, page, ref } from "../test/assetFixtures";
import { classificationRef, database } from "../test/databaseFixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { lineageColumn, lineagePath, lineagePaths, lineagePathStep, lineageTable, shopLineage, shopLineagePaths } from "../test/lineageFixtures";
import { renderWithProviders } from "../test/render";

vi.mock("@xyflow/react", () => import("../test/reactFlowStub"));

// The list of paths on the Lineage screen, driven through the page: what it asks, what it says, and what the address holds.

function Location() {
  const location = useLocation();
  return <output data-testid="location">{location.pathname + location.search}</output>;
}

/** What a picker is offered. */
const ENDS = [asset({ id: 1, name: "orders", path: "shop.public.orders" }), asset({ id: 4, name: "customer_totals", path: "shop.public.customer_totals" })];

/** What a picker is offered besides, from two typed characters on. */
const END_COLUMNS = [column({ id: 22, name: "quantity", path: "shop.public.order_items.quantity" })];

/** The answer echoes the question, as the server's does. */
const answering = (answer: LineagePaths) => (url: string) => {
  const query = new URL(url, "http://x").searchParams;
  const id = (name: string) => (query.has(name) ? Number(query.get(name)) : null);
  return jsonResponse(200, { ...answer, level: query.get("level"), fromId: id("fromId"), toId: id("toId") });
};

function setup(answer: LineagePaths = shopLineagePaths(), extra: MockRoute[] = []) {
  const fetchMock = mockFetch([
    ...extra,
    { match: "/api/v1/lineage/paths", respond: answering(answer) },
    { match: "/api/v1/saved-filters", respond: () => jsonResponse(200, page([])) },
    { match: "/api/v1/lineage", respond: () => jsonResponse(200, shopLineage()) },
    { match: "/api/v1/databases", respond: () => jsonResponse(200, page([database({ id: 1, name: "shop" })])) },
    { match: /\/api\/v1\/assets\/\d+\/links$/, respond: () => jsonResponse(200, { items: [], truncated: false }) },
    { match: /\/api\/v1\/assets\?.*kind=SCHEMA/, respond: () => jsonResponse(200, page([])) },
    { match: /\/api\/v1\/assets\?.*kind=COLUMN/, respond: () => jsonResponse(200, page(END_COLUMNS)) },
    { match: "/api/v1/assets", respond: () => jsonResponse(200, page(ENDS)) },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}

type Setup = ReturnType<typeof setup>;

const asked = (fetchMock: Setup) =>
  fetchMock.mock.calls
    .map(([url]) => new URL(String(url), "http://x"))
    .filter((url) => url.pathname === "/api/v1/lineage/paths")
    .map((url) => Object.fromEntries(url.searchParams));
const address = () => new URL(screen.getByTestId("location").textContent ?? "", "http://x").searchParams;

function renderPage(route = "/lineage?view=paths") {
  return renderWithProviders(
    <>
      <Lineage />
      <Location />
    </>,
    { route },
  );
}

const table = () => screen.findByRole("table", { name: "Paths" });
const opener = (from: string, to: string) => screen.getByRole("button", { name: `Steps from shop.public.${from} to shop.public.${to}` });
/** The row of the table that holds the opener of these two ends. */
const row = (from: string, to: string) => opener(from, to).closest("tr")!;
const from = () => screen.getByRole("combobox", { name: "From" });
const to = () => screen.getByRole("combobox", { name: "To" });
/** What holds the two pickers: where the keyboard goes when a button has taken itself away. */
const above = () => from().closest<HTMLElement>("[tabindex='-1']")!;
const pickerCalls = (fetchMock: Setup) =>
  fetchMock.mock.calls
    .map(([url]) => new URL(String(url), "http://x"))
    .filter((url) => url.pathname === "/api/v1/assets")
    .map((url) => Object.fromEntries(url.searchParams));
/** What the pickers asked for one typed term. */
const pickerCallsFor = (fetchMock: Setup, term: string) => pickerCalls(fetchMock).filter((call) => call.q === term);

describe("the list of paths", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("asks for the tables of everything, narrowed by the database of the filters", async () => {
    const fetchMock = setup();
    renderPage("/lineage?view=paths&databaseId=1");
    await table();
    expect(asked(fetchMock)).toEqual([{ level: "TABLE", databaseId: "1" }]);
  });

  test("asks about an end without the database, and says that the filter does not apply", async () => {
    const fetchMock = setup();
    renderPage("/lineage?view=paths&databaseId=1&fromId=1&level=COLUMN");
    await waitFor(() => expect(asked(fetchMock)).toEqual([{ level: "COLUMN", fromId: "1" }]));
    await userEvent.setup().click(screen.getByRole("button", { name: /^Filters/ }));
    expect(screen.getByText("While From or To is chosen, the database filter does not apply.")).toBeInTheDocument();
  });

  test("the level is chosen above the list and lives in the address", async () => {
    const user = userEvent.setup();
    const fetchMock = setup();
    renderPage();
    await table();
    await user.click(screen.getByRole("radio", { name: "Columns" }));
    await waitFor(() => expect(address().get("level")).toBe("COLUMN"));
    await waitFor(() => expect(asked(fetchMock).at(-1)).toEqual({ level: "COLUMN" }));
    await user.click(screen.getByRole("radio", { name: "Tables" }));
    await waitFor(() => expect(address().has("level")).toBe(false));
  });

  test("a row says from where to where, in how many steps, what happens and whether it crosses databases", async () => {
    setup();
    renderPage();
    const list = await table();
    const headers = within(list).getAllByRole("columnheader").map((header) => header.firstChild?.textContent);
    expect(headers).toEqual(["From", "To", "Steps", "What happens to the data", "Databases", "Ways", "To check"]);
    const cells = within(row("orders", "customer_totals")).getAllByRole("cell");
    expect(within(cells[1]).getByRole("link", { name: "orders" })).toHaveAttribute("href", "/assets/1");
    expect(cells[1]).toHaveTextContent("shop.public");
    // The name may break after its underscore, so it is read as text.
    expect(within(cells[2]).getByRole("link")).toHaveTextContent("customer_totals");
    expect(within(cells[2]).getByRole("link")).toHaveAttribute("href", "/assets/4");
    expect(cells[3]).toHaveTextContent("2");
    expect(cells[4]).toHaveTextContent("Copied as is");
    expect(cells[4]).toHaveTextContent("Aggregated");
    expect(cells[4]).toHaveTextContent("Not stated");
    expect(cells[5]).toHaveTextContent("Stays in shop");
    expect(cells[6]).toHaveTextContent("1");
    expect(
      screen.getByText("Every starting point with every end point its data reaches. A step is a flow between two tables."),
    ).toBeInTheDocument();
  });

  test("a path through two databases says so, one that goes further says where, and a count that stopped is at least that", async () => {
    const shop = shopLineagePaths();
    setup(
      shopLineagePaths({
        tables: shop.tables.map((entry) => (entry.id === 4 ? { ...entry, databaseId: 2, databaseName: "warehouse" } : entry)),
        paths: [lineagePath([1, 3, 4], { ways: 7, waysCut: true, moreUpstream: true, moreDownstream: true })],
      }),
    );
    renderPage();
    await table();
    const found = screen
      .getByRole("button", { name: "Steps from shop.public.orders to warehouse.public.customer_totals" })
      .closest("tr")!;
    expect(found).toHaveTextContent("Crosses databases: shop → warehouse");
    expect(found).toHaveTextContent("7 or more");
    expect(within(found).getByText("comes from further")).toBeInTheDocument();
    expect(found).toHaveTextContent("(This is not where the data starts.");
    expect(within(found).getByText("goes on")).toBeInTheDocument();
    expect(found).toHaveTextContent("more than 10 steps away");
  });

  const gdpr = classificationRef();
  const pci = classificationRef({ id: 2, key: "pci", name: "PCI DSS" });
  /** The step from `order_items` to check for one, and the one both paths end with for two. */
  const flagged = () => {
    const shop = shopLineagePaths();
    return shopLineagePaths({
      classifications: [gdpr, pci],
      steps: shop.steps.map((step) => {
        if (step.fromId === 2) return { ...step, toCheck: [2] };
        return step.fromId === 3 ? { ...step, toCheck: [1] } : step;
      }),
    });
  };
  const checkCell = (start: string) => within(row(start, "customer_totals")).getAllByRole("cell").at(-1)!;

  test("a path says in words what it is to check for, from any of its steps, in the order of the registry", async () => {
    setup(flagged());
    renderPage();
    await table();
    expect(screen.getByText("To check")).toHaveAccessibleDescription(
      /^A classification here means that at one of the steps of the path a column is made from a column marked with it/,
    );
    expect(screen.getByText("To check")).toHaveAttribute("tabindex", "0");
    const both = checkCell("order_items");
    expect(within(both).getAllByText(/^(GDPR|PCI DSS)$/).map((badge) => badge.textContent)).toEqual(["GDPR", "PCI DSS"]);
    // The badge repeats by row, so it is no tab stop, and what it means is text after it.
    expect(both).toHaveTextContent("(To check: a column on this path is made from one marked GDPR and is not marked itself.");
    expect(both.querySelector("[tabindex]")).toBeNull();
    const one = checkCell("orders");
    expect(within(one).getByText("GDPR")).toBeInTheDocument();
    expect(within(one).queryByText("PCI DSS")).not.toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("the opened row says which step is to check, and leads to the list of each classification", async () => {
    const user = userEvent.setup();
    setup(flagged());
    renderPage();
    await table();
    await user.click(opener("orders", "customer_totals"));
    const [first, second] = screen.getAllByRole("listitem");
    expect(first).not.toHaveTextContent("To check");
    expect(within(second).getByText("To check: GDPR")).toBeInTheDocument();
    expect(second).toHaveTextContent("A column of the second table is made from a column of the first that is marked GDPR");
    expect(screen.getByRole("link", { name: "All results to check for GDPR in the catalog" })).toHaveAttribute(
      "href",
      "/results-to-check?classification=gdpr",
    );
    expect(screen.queryByRole("link", { name: /results to check for PCI DSS/ })).not.toBeInTheDocument();
  });

  test("at the level of columns a step to check speaks of its two columns", async () => {
    const user = userEvent.setup();
    setup(
      lineagePaths({
        tables: [
          lineageTable({ id: 1, name: "orders", columns: [lineageColumn({ id: 11, name: "email" })] }),
          lineageTable({ id: 3, name: "report", columns: [lineageColumn({ id: 31, name: "city" })] }),
        ],
        classifications: [gdpr],
        steps: [lineagePathStep(11, 31, { tableLinks: 0, columnLinks: 1, toCheck: [1] })],
        paths: [lineagePath([11, 31])],
      }),
    );
    renderPage("/lineage?view=paths&level=COLUMN");
    await table();
    await user.click(opener("orders.email", "report.city"));
    expect(screen.getByRole("listitem")).toHaveTextContent("The second column is made from the first, which is marked GDPR");
  });

  test("a path with nothing found says nothing, and offers no list", async () => {
    const user = userEvent.setup();
    setup();
    renderPage();
    await table();
    expect(checkCell("orders")).toHaveTextContent(/^$/);
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    await user.click(opener("orders", "customer_totals"));
    expect(screen.queryByRole("link", { name: /results to check/ })).not.toBeInTheDocument();
  });

  test("an answer that could not tell what is to check says so, and no path reads as having nothing", async () => {
    setup(shopLineagePaths({ checksLeftOut: true }));
    renderPage();
    await table();
    expect(screen.getByRole("alert")).toHaveTextContent("Results to check are not shown");
    expect(screen.getByRole("alert")).toHaveTextContent("This does not mean that there is nothing.");
    expect(checkCell("orders")).toHaveTextContent("Not known");
    expect(checkCell("order_items")).toHaveTextContent("Not known");
  });

  test("the column of ways says what it counts, to the keyboard too", async () => {
    setup();
    renderPage();
    await table();
    expect(screen.getByText("Ways")).toHaveAccessibleDescription(
      "How many different paths of at most 10 steps join the two ends among the flows searched. The row shows the shortest.",
    );
    expect(screen.getByText("Ways")).toHaveAttribute("tabindex", "0");
  });

  test("with both ends chosen every way is a row, so there is no column of ways", async () => {
    setup();
    renderPage("/lineage?view=paths&fromId=1&toId=4");
    await table();
    expect(screen.queryByRole("columnheader", { name: "Ways" })).not.toBeInTheDocument();
    expect(screen.getByText(/^Every way from shop\.public\.orders to shop\.public\.customer_totals, the shortest first\./)).toBeInTheDocument();
  });

  test("the ways between two chosen ends are told apart by what they go through", async () => {
    const shop = shopLineagePaths();
    setup({ ...shop, steps: [...shop.steps, lineagePathStep(1, 4)], paths: [lineagePath([1, 4]), lineagePath([1, 3, 4])] });
    renderPage("/lineage?view=paths&fromId=1&toId=4");
    await table();
    expect(screen.getByRole("columnheader", { name: "Through" })).toBeInTheDocument();
    expect(within(row("orders", "customer_totals")).getByText("Directly")).toBeInTheDocument();
    const through = screen.getByRole("button", {
      name: "Steps from shop.public.orders to shop.public.customer_totals through order_totals",
    });
    expect(within(through.closest("tr")!).getAllByRole("cell").at(3)).toHaveTextContent("order_totals");
  });

  test("tables of one name in different schemas are told apart where a way goes through them", async () => {
    const shop = shopLineagePaths();
    const twin = lineageTable({ id: 5, name: "order_totals", schemaName: "archive" });
    setup({
      ...shop,
      tables: [...shop.tables, twin],
      steps: [...shop.steps, lineagePathStep(1, 5), lineagePathStep(5, 4)],
      paths: [lineagePath([1, 3, 4]), lineagePath([1, 5, 4])],
    });
    renderPage("/lineage?view=paths&fromId=1&toId=4");
    await table();
    for (const through of ["shop.public.order_totals", "shop.archive.order_totals"]) {
      const found = screen.getByRole("button", {
        name: `Steps from shop.public.orders to shop.public.customer_totals through ${through}`,
      });
      expect(within(found.closest("tr")!).getAllByRole("cell").at(3)).toHaveTextContent(through);
    }
  });

  test("after 'Show in the picture' the keyboard is in the picture", async () => {
    const user = userEvent.setup();
    setup();
    renderPage();
    await table();
    await user.click(opener("orders", "customer_totals"));
    await user.click(screen.getByRole("link", { name: "Show in the picture" }));
    await waitFor(() => expect(screen.queryByRole("table", { name: "Paths" })).not.toBeInTheDocument());
    const controls = screen.getByText(/^A line points in the direction/).closest("[tabindex='-1']");
    await waitFor(() => expect(controls).toHaveFocus());
  });

  test.each([
    ["fromId=1", "From shop.public.orders to every end point its data reaches."],
    ["toId=4", "Into shop.public.customer_totals from every starting point whose data reaches it."],
  ])("says above the table what the rows of %s are", async (query, sentence) => {
    setup();
    renderPage(`/lineage?view=paths&${query}`);
    await table();
    expect(screen.getByText(new RegExp(`^${sentence.replaceAll(".", "\\.")}`))).toBeInTheDocument();
  });

  test("a row opens on its steps, and closes again", async () => {
    const user = userEvent.setup();
    setup();
    renderPage();
    await table();
    const button = opener("orders", "customer_totals");
    expect(button).toHaveAttribute("aria-expanded", "false");
    expect(screen.queryByRole("listitem")).not.toBeInTheDocument();
    await user.click(button);
    expect(button).toHaveAttribute("aria-expanded", "true");
    expect(document.getElementById(button.getAttribute("aria-controls")!)).toContainElement(screen.getAllByRole("listitem")[0]);
    const [first, second] = screen.getAllByRole("listitem");
    expect(first).toHaveTextContent("shop.public.orders to shop.public.order_totals");
    expect(first).toHaveTextContent("Copied as is, Not stated. Who says so: From the database.");
    expect(first).toHaveTextContent("Links between columns: 2, between the tables themselves: 1.");
    expect(first).not.toHaveTextContent("No link says which columns.");
    expect(second).toHaveTextContent("shop.public.order_totals to shop.public.customer_totals");
    expect(screen.getByRole("link", { name: "Show in the picture" })).toHaveAttribute(
      "href",
      "/lineage?focusId=1&upstream=0&downstream=2&filters=none",
    );
    await user.click(button);
    expect(screen.queryByRole("listitem")).not.toBeInTheDocument();
    expect(button).toHaveAttribute("aria-expanded", "false");
  });

  test("a step of tables with no link between columns says so", async () => {
    const user = userEvent.setup();
    setup(
      shopLineagePaths({
        steps: [lineagePathStep(1, 3, { columnLinks: 0, unstated: false, transformations: ["TRANSFORMED"], provenances: ["USER", "AGENT"] })],
        paths: [lineagePath([1, 3])],
      }),
    );
    renderPage();
    await table();
    await user.click(opener("orders", "order_totals"));
    const step = screen.getByRole("listitem");
    expect(step).toHaveTextContent("Transformed. Who says so: Entered by a person, Entered by an agent.");
    expect(step).toHaveTextContent("No link says which columns.");
  });

  test("at the level of columns a step counts no links, and the picture lights the column", async () => {
    const user = userEvent.setup();
    setup(
      lineagePaths({
        tables: [
          lineageTable({ id: 1, name: "orders", columns: [lineageColumn({ id: 11, name: "id" })] }),
          lineageTable({ id: 3, name: "order_totals", columns: [lineageColumn({ id: 31, name: "order_id" })] }),
        ],
        steps: [lineagePathStep(11, 31, { tableLinks: 0, columnLinks: 1, transformations: ["COPY"], unstated: false })],
        paths: [lineagePath([11, 31])],
      }),
    );
    renderPage("/lineage?view=paths&level=COLUMN&toId=31");
    await table();
    await user.click(opener("orders.id", "order_totals.order_id"));
    expect(screen.getByRole("listitem")).not.toHaveTextContent("Links between columns");
    expect(screen.getByText(/A step is a link between two columns\./)).toBeInTheDocument();
    // Only the end of the data was asked for, so the picture is focused there.
    expect(screen.getByRole("link", { name: "Show in the picture" })).toHaveAttribute(
      "href",
      "/lineage?focusId=3&columnId=31&upstream=1&downstream=0&filters=none",
    );
  });

  test.each([
    ["", "The list holds at most 500 paths, and one search reads and follows a limited number of links. Narrow the list with the database filter, a From or a To, to see the rest."],
    ["&fromId=1", "The list holds at most 500 paths, and one search reads and follows a limited number of links. Choose the other end as well to see every way between the two."],
    ["&toId=4", "The list holds at most 500 paths, and one search reads and follows a limited number of links. Choose the other end as well to see every way between the two."],
    ["&fromId=1&toId=4", "There are more ways between these two than the list holds or one search follows. The shortest it found are listed."],
  ])("an answer that leaves paths out says what to do about the question %s", async (query, text) => {
    setup(shopLineagePaths({ truncated: true }));
    renderPage(`/lineage?view=paths${query}`);
    await table();
    expect(screen.getByRole("alert")).toHaveTextContent("Not every path is listed");
    expect(screen.getByRole("alert")).toHaveTextContent(text);
  });

  test("too much lineage for one list is said, and not as nothing to feed", async () => {
    setup(lineagePaths({ truncated: true }));
    renderPage();
    expect(await screen.findByRole("alert")).toHaveTextContent("Too much lineage for one list");
    // True with a database filter too: nothing tells the reader to choose what is chosen, or speaks of the whole catalog.
    expect(screen.getByRole("alert")).toHaveTextContent("There are more flows than one search reads, so no path is listed. Choose a From or a To.");
    expect(screen.queryByText("No lineage in the catalog yet")).not.toBeInTheDocument();
    expect(screen.queryByRole("table")).not.toBeInTheDocument();
  });

  test("a question whose answer was cut to nothing says that, not that there is nothing", async () => {
    setup(lineagePaths({ truncated: true, tables: shopLineage().tables }));
    renderPage("/lineage?view=paths&fromId=1");
    expect(await screen.findByRole("alert")).toHaveTextContent("Not every path is listed");
    expect(screen.queryByText("shop.public.orders feeds nothing")).not.toBeInTheDocument();
  });

  test.each(["fromId=1", "toId=4", "fromId=1&toId=4"])(
    "a search about %s that stopped before it found a way says that there may be one",
    async (query) => {
      setup(lineagePaths({ truncated: true, tables: shopLineage().tables }));
      renderPage(`/lineage?view=paths&${query}`);
      expect(await screen.findByRole("alert")).toHaveTextContent("The search stopped before it found a way, so there may be one.");
      expect(screen.queryByRole("table")).not.toBeInTheDocument();
    },
  );

  const nothing = lineagePaths({ tables: shopLineage().tables });

  test.each([
    ["", "No lineage in the catalog yet", /Lineage is read from the views/],
    ["&databaseId=1", "No flow touches this database", /Clear the filter/],
    ["&fromId=1", "shop.public.orders feeds nothing", null],
    ["&toId=4", "Nothing feeds shop.public.customer_totals", null],
    ["&fromId=4&toId=1", "No way from shop.public.customer_totals to shop.public.orders", /Not in this direction within 10 steps/],
  ])("with no path for %s it says what that means", async (query, label, hint) => {
    setup(nothing);
    renderPage(`/lineage?view=paths${query}`);
    expect(await screen.findByText(label)).toBeInTheDocument();
    if (hint) expect(screen.getByText(hint)).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Show paths of tables" })).not.toBeInTheDocument();
    expect(screen.queryByRole("table")).not.toBeInTheDocument();
  });

  test.each([
    ["", "No link between columns"],
    ["&fromId=1", "shop.public.orders feeds nothing"],
  ])("with no path between columns for %s it leads to the paths of tables", async (query, label) => {
    const user = userEvent.setup();
    const fetchMock = setup(nothing);
    renderPage(`/lineage?view=paths&level=COLUMN${query}`);
    expect(await screen.findByText(label)).toBeInTheDocument();
    expect(screen.getByText(/At this level only links between columns count/)).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Show paths of tables" }));
    await waitFor(() => expect(asked(fetchMock).at(-1)?.level).toBe("TABLE"));
    // The button took itself away: the keyboard is above the list, not on the body.
    await waitFor(() => expect(above()).toHaveFocus());
  });

  test.each([
    [404, "A chosen end is not in the catalog", "It was removed, or its database left the catalog."],
    [400, "The paths could not be loaded", "Paths are listed for tables and columns, not for a database or a schema."],
  ])("an end the server refuses with %i can be cleared", async (status, title, text) => {
    const user = userEvent.setup();
    const fetchMock = setup(shopLineagePaths(), [
      { match: /\/api\/v1\/lineage\/paths\?.*fromId=/, respond: () => jsonResponse(status, {}) },
    ]);
    renderPage("/lineage?view=paths&fromId=5&toId=4");
    expect(await screen.findByRole("alert")).toHaveTextContent(title);
    expect(screen.getByRole("alert")).toHaveTextContent(text);
    await user.click(screen.getByRole("button", { name: "Clear From and To" }));
    await table();
    expect(address().has("fromId")).toBe(false);
    expect(address().has("toId")).toBe(false);
    expect(asked(fetchMock).at(-1)).toEqual({ level: "TABLE" });
    await waitFor(() => expect(above()).toHaveFocus());
  });

  test("a busy server is told, and asked again on request", async () => {
    const user = userEvent.setup();
    let calls = 0;
    setup(shopLineagePaths(), [
      {
        match: "/api/v1/lineage/paths",
        respond: (url) => (calls++ === 0 ? jsonResponse(429, {}) : answering(shopLineagePaths())(url)),
      },
    ]);
    renderPage();
    expect(await screen.findByRole("alert")).toHaveTextContent("Too many path searches are running right now. Try again in a moment.");
    await user.click(screen.getByRole("button", { name: "Try again" }));
    await table();
    await waitFor(() => expect(above()).toHaveFocus());
  });

  test.each([
    ["", 500],
    ["", 404],
    ["&fromId=1", 500],
  ])("any other failure of %s is a load that failed (%i)", async (query, status) => {
    setup(shopLineagePaths(), [{ match: "/api/v1/lineage/paths", respond: () => jsonResponse(status, {}) }]);
    renderPage(`/lineage?view=paths${query}`);
    expect(await screen.findByRole("alert")).toHaveTextContent("The paths could not be loaded");
    expect(screen.getByRole("alert")).toHaveTextContent(String(status));
    expect(screen.queryByRole("button", { name: "Clear From and To" })).not.toBeInTheDocument();
  });

  test("the previous answer stays up, marked busy, while the next is on its way", async () => {
    const user = userEvent.setup();
    let release: (() => void) | undefined;
    const fetchMock = setup(shopLineagePaths(), [
      {
        match: /\/api\/v1\/lineage\/paths\?.*level=COLUMN/,
        respond: (url) => new Promise<Response>((resolve) => (release = () => resolve(answering(lineagePaths())(url)))),
      },
    ]);
    renderPage();
    const list = await table();
    await user.click(opener("orders", "customer_totals"));
    expect(list.closest("[aria-busy]")).toHaveAttribute("aria-busy", "false");
    await user.click(screen.getByRole("radio", { name: "Columns" }));
    await waitFor(() => expect(screen.getByRole("table").closest("[aria-busy]")).toHaveAttribute("aria-busy", "true"));
    expect(screen.getAllByRole("listitem")).toHaveLength(2);
    release?.();
    expect(await screen.findByText("No link between columns")).toBeInTheDocument();
    expect(fetchMock).toHaveBeenCalled();
  });

  test("opened rows go with their answer", async () => {
    const user = userEvent.setup();
    setup();
    renderPage();
    await table();
    await user.click(opener("orders", "customer_totals"));
    await user.click(screen.getByRole("radio", { name: "Columns" }));
    await waitFor(() => expect(screen.getByText(/A step is a link between two columns/)).toBeInTheDocument());
    expect(screen.queryByRole("listitem")).not.toBeInTheDocument();
    expect(opener("orders", "customer_totals")).toHaveAttribute("aria-expanded", "false");
  });

  describe("From and To", () => {
    test("search the tables that take part in lineage, and nothing before one of them is opened", async () => {
      const user = userEvent.setup();
      const fetchMock = setup();
      renderPage("/lineage?view=paths&fromId=1");
      await table();
      expect(pickerCalls(fetchMock)).toEqual([]);
      await waitFor(() => expect(from()).toHaveValue("shop.public.orders"));
      expect(pickerCalls(fetchMock)).toEqual([]);
      await user.click(to());
      await waitFor(() => expect(pickerCalls(fetchMock)).toEqual([{ kind: "TABLE", linked: "DERIVED_FROM", sort: "path", page: "1", pageSize: "20" }]));
      await user.type(to(), "cust");
      await waitFor(() => expect(pickerCalls(fetchMock).at(-1)).toMatchObject({ q: "cust" }));
    });

    test("search columns too, but only from two typed characters", async () => {
      const user = userEvent.setup();
      const fetchMock = setup();
      renderPage();
      await table();
      const asks = { linked: "DERIVED_FROM", sort: "path", page: "1", pageSize: "20" };
      await user.type(to(), "q");
      await waitFor(() => expect(pickerCallsFor(fetchMock, "q")).toEqual([{ ...asks, kind: "TABLE", q: "q" }]));
      await user.type(to(), "u");
      await waitFor(() =>
        expect(pickerCallsFor(fetchMock, "qu")).toEqual([
          { ...asks, kind: "TABLE", q: "qu" },
          { ...asks, kind: "COLUMN", q: "qu" },
        ]),
      );
      expect(pickerCalls(fetchMock).filter((call) => call.kind === "COLUMN")).toHaveLength(1);
      // The tables first, then the columns, each as the server sorted them.
      await waitFor(() =>
        expect(screen.getAllByRole("option").map((option) => option.textContent)).toEqual([
          "shop.public.orders",
          "shop.public.customer_totals",
          "shop.public.order_items.quantity",
        ]),
      );
    });

    test("a chosen column goes into the address with the level of columns", async () => {
      const user = userEvent.setup();
      const fetchMock = setup();
      renderPage();
      await table();
      await user.type(from(), "quant");
      await user.click(await screen.findByRole("option", { name: "shop.public.order_items.quantity" }));
      await waitFor(() => expect(address().get("fromId")).toBe("22"));
      expect(address().get("level")).toBe("COLUMN");
      expect(screen.getByRole("radio", { name: "Columns" })).toBeChecked();
      await waitFor(() => expect(asked(fetchMock).at(-1)).toEqual({ level: "COLUMN", fromId: "22" }));
      expect(from()).toHaveValue("shop.public.order_items.quantity");
    });

    test("a chosen table leaves the level of columns as it is", async () => {
      const user = userEvent.setup();
      const fetchMock = setup();
      renderPage("/lineage?view=paths&level=COLUMN");
      await table();
      await user.type(to(), "cust");
      await user.click(await screen.findByRole("option", { name: "shop.public.customer_totals" }));
      await waitFor(() => expect(asked(fetchMock).at(-1)).toEqual({ level: "COLUMN", toId: "4" }));
      expect(address().get("level")).toBe("COLUMN");
    });

    test("a column offered from what one picker found already still switches to columns in the other", async () => {
      const user = userEvent.setup();
      let columnReads = 0;
      setup(shopLineagePaths(), [
        {
          match: /\/api\/v1\/assets\?.*kind=COLUMN/,
          // The first read answers and no later one does, so what the second picker offers comes from the cache.
          respond: () => (++columnReads === 1 ? jsonResponse(200, page(END_COLUMNS)) : new Promise<Response>(() => {})),
        },
      ]);
      renderPage();
      await table();
      await user.type(from(), "quant");
      await screen.findByRole("option", { name: "shop.public.order_items.quantity" });
      await user.tab();
      expect(address().has("fromId")).toBe(false);
      await user.type(to(), "quant");
      await user.click(await screen.findByRole("option", { name: "shop.public.order_items.quantity" }));
      await waitFor(() => expect(address().get("toId")).toBe("22"));
      expect(address().get("level")).toBe("COLUMN");
    });

    test("a chosen table goes into the address, is named by the answer, and can be cleared", async () => {
      const user = userEvent.setup();
      const fetchMock = setup();
      renderPage();
      await table();
      expect(from()).toHaveAttribute("placeholder", "Every starting point");
      expect(to()).toHaveAttribute("placeholder", "Every end point");
      await user.click(to());
      await user.click(await screen.findByRole("option", { name: "shop.public.customer_totals" }));
      await waitFor(() => expect(address().get("toId")).toBe("4"));
      await waitFor(() => expect(asked(fetchMock).at(-1)).toEqual({ level: "TABLE", toId: "4" }));
      await waitFor(() => expect(to()).toHaveValue("shop.public.customer_totals"));
      await user.click(screen.getByRole("button", { name: "Clear To" }));
      expect(address().has("toId")).toBe(false);
      expect(to()).toHaveValue("");
      await user.click(from());
      await user.click(await screen.findByRole("option", { name: "shop.public.orders" }));
      await waitFor(() => expect(address().get("fromId")).toBe("1"));
      await user.click(screen.getByRole("button", { name: "Clear From" }));
      expect(address().has("fromId")).toBe(false);
    });

    test("an end reads as its number until an answer names it", async () => {
      setup(shopLineagePaths(), [{ match: /\/api\/v1\/lineage\/paths\?.*fromId=/, respond: () => jsonResponse(500, {}) }]);
      renderPage("/lineage?view=paths&fromId=7");
      expect(await screen.findByRole("alert")).toBeInTheDocument();
      expect(from()).toHaveValue("#7");
    });

    test("are cleared from the keyboard, which stays above the list", async () => {
      const user = userEvent.setup();
      setup();
      renderPage("/lineage?view=paths&fromId=1");
      await table();
      await waitFor(() => expect(from()).toHaveValue("shop.public.orders"));
      const clear = screen.getByRole("button", { name: "Clear From" });
      expect(clear).toHaveAttribute("tabindex", "0");
      clear.focus();
      await user.keyboard("{Enter}");
      expect(address().has("fromId")).toBe(false);
      await waitFor(() => expect(above()).toHaveFocus());
    });

    test("a picked table keeps its name while the answer is on its way, and after one that failed", async () => {
      const user = userEvent.setup();
      let calls = 0;
      let release: (() => void) | undefined;
      setup(shopLineagePaths(), [
        {
          match: /\/api\/v1\/lineage\/paths\?.*toId=/,
          respond: () => {
            calls++;
            return new Promise<Response>((resolve) => (release = () => resolve(jsonResponse(429, {}))));
          },
        },
      ]);
      renderPage();
      await table();
      await user.click(to());
      await user.click(await screen.findByRole("option", { name: "shop.public.customer_totals" }));
      await waitFor(() => expect(calls).toBe(1));
      expect(to()).toHaveValue("shop.public.customer_totals");
      release?.();
      expect(await screen.findByRole("alert")).toHaveTextContent("Too many path searches");
      expect(to()).toHaveValue("shop.public.customer_totals");
    });

    test("an end an earlier answer named stays named when a later read fails", async () => {
      const user = userEvent.setup();
      setup(shopLineagePaths(), [{ match: /\/api\/v1\/lineage\/paths\?.*level=COLUMN/, respond: () => jsonResponse(500, {}) }]);
      renderPage("/lineage?view=paths&fromId=1");
      await table();
      await waitFor(() => expect(from()).toHaveValue("shop.public.orders"));
      await user.click(screen.getByRole("radio", { name: "Columns" }));
      expect(await screen.findByRole("alert")).toBeInTheDocument();
      expect(from()).toHaveValue("shop.public.orders");
    });

    test("a row's end is named at once when a row narrows the question to it", async () => {
      const user = userEvent.setup();
      setup(shopLineagePaths(), [{ match: /\/api\/v1\/lineage\/paths\?.*fromId=/, respond: () => jsonResponse(500, {}) }]);
      renderPage();
      await table();
      await user.click(opener("orders", "customer_totals"));
      await user.click(screen.getByRole("button", { name: "Only paths from shop.public.orders" }));
      expect(await screen.findByRole("alert")).toBeInTheDocument();
      expect(from()).toHaveValue("shop.public.orders");
    });

    test("a name that arrives while the person types leaves the typed text alone", async () => {
      const user = userEvent.setup();
      let release: (() => void) | undefined;
      setup(shopLineagePaths(), [
        {
          match: /\/api\/v1\/lineage\/paths\?.*fromId=/,
          respond: (url) => new Promise<Response>((resolve) => (release = () => resolve(answering(shopLineagePaths())(url)))),
        },
      ]);
      renderPage("/lineage?view=paths&fromId=1");
      await waitFor(() => expect(release).toBeDefined());
      expect(from()).toHaveValue("#1");
      await user.clear(from());
      await user.type(from(), "cust");
      release?.();
      await table();
      expect(from()).toHaveValue("cust");
      // Left without a choice, the box is the pick's again, now by its name.
      await user.tab();
      await waitFor(() => expect(from()).toHaveValue("shop.public.orders"));
    });

    test("are swapped by one button, which is off while neither is chosen", async () => {
      const user = userEvent.setup();
      const fetchMock = setup();
      renderPage();
      await table();
      const swap = screen.getByRole("button", { name: "Swap From and To" });
      expect(swap).toBeDisabled();
      await user.click(to());
      await user.click(await screen.findByRole("option", { name: "shop.public.customer_totals" }));
      await user.click(swap);
      expect(address().get("fromId")).toBe("4");
      expect(address().has("toId")).toBe(false);
      await waitFor(() => expect(asked(fetchMock).at(-1)).toEqual({ level: "TABLE", fromId: "4" }));
    });

    test("say that paths of tables read a column as its table", async () => {
      const shop = shopLineage();
      setup(shopLineagePaths({ tables: shop.tables }));
      renderPage("/lineage?view=paths&fromId=22&toId=41");
      expect(
        await screen.findByText(
          "Paths of tables: shop.public.order_items.quantity stands for its table. Switch to columns to follow the column itself.",
        ),
      ).toBeInTheDocument();
      expect(screen.getByText(/^Paths of tables: shop\.public\.customer_totals\.customer_id stands for its table/)).toBeInTheDocument();
      expect(from()).toHaveValue("shop.public.order_items.quantity");
    });

    test("say that paths of columns read a table as all of its columns", async () => {
      setup(shopLineagePaths());
      renderPage("/lineage?view=paths&level=COLUMN&fromId=1");
      expect(await screen.findByText("Paths of columns: shop.public.orders stands for all of its columns.")).toBeInTheDocument();
      expect(screen.queryByText(/stands for its table/)).not.toBeInTheDocument();
    });

    test("have one line that says what they search", async () => {
      setup();
      renderPage();
      await table();
      expect(screen.getByText(/^Both search the tables of the whole catalog that take part in lineage\./)).toBeInTheDocument();
      expect(screen.queryByText(/stands for/)).not.toBeInTheDocument();
    });
  });

  describe("an opened row", () => {
    const twice = () => shopLineagePaths({ paths: [lineagePath([1, 3, 4], { ways: 2 })] });

    test.each([
      ["Only paths from shop.public.orders", { fromId: "1" }],
      ["Only paths into shop.public.customer_totals", { toId: "4" }],
      ["Every way between these two", { fromId: "1", toId: "4" }],
    ])("\"%s\" changes the question and leaves the keyboard on the pickers", async (action, ends) => {
      const user = userEvent.setup();
      const fetchMock = setup(twice());
      renderPage();
      await table();
      await user.click(opener("orders", "customer_totals"));
      await user.click(screen.getByRole("button", { name: action }));
      await waitFor(() => expect(asked(fetchMock).at(-1)).toEqual({ level: "TABLE", ...ends }));
      await waitFor(() => expect(above()).toHaveFocus());
      expect(screen.queryByRole("listitem")).not.toBeInTheDocument();
    });

    test("offers no other way where there is one, and not an end that is asked for already", async () => {
      const user = userEvent.setup();
      setup();
      renderPage("/lineage?view=paths&fromId=1");
      await table();
      await user.click(opener("orders", "customer_totals"));
      expect(screen.queryByRole("button", { name: "Only paths from shop.public.orders" })).not.toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Only paths into shop.public.customer_totals" })).toBeInTheDocument();
      expect(screen.queryByRole("button", { name: "Every way between these two" })).not.toBeInTheDocument();
    });

    test("offers every way where the count stopped", async () => {
      const user = userEvent.setup();
      setup(shopLineagePaths({ paths: [lineagePath([1, 3, 4], { waysCut: true })] }));
      renderPage("/lineage?view=paths&toId=4");
      await table();
      await user.click(opener("orders", "customer_totals"));
      expect(screen.queryByRole("button", { name: "Only paths into shop.public.customer_totals" })).not.toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Every way between these two" })).toBeInTheDocument();
    });
  });
});

describe("the notes of an opened row of the list of paths", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  // orders (1) to order_totals (3) was linked by a person; order_totals to customer_totals (4) is declared by the database.
  const linked = (overrides: Partial<LineagePaths> = {}) =>
    shopLineagePaths({
      steps: [lineagePathStep(1, 3, { provenances: ["DATABASE", "USER"] }), lineagePathStep(3, 4)],
      paths: [lineagePath([1, 3, 4])],
      ...overrides,
    });
  /** A link from column `from` of orders to column `to` of order_totals, stored as the server stores it: the result is its source. */
  const derived = (id: number, from: string, to: string, note: string | null) =>
    link({
      id,
      kind: "DERIVED_FROM",
      source: ref({ id: 300 + id, name: to, tableId: 3 }),
      target: ref({ id: 100 + id, name: from, tableId: 1 }),
      note,
    });
  const linksOf = (id: number, respond: () => Response): MockRoute => ({ match: `/api/v1/assets/${id}/links`, respond });
  const answered = (items: ReturnType<typeof link>[], truncated = false) => linksOf(3, () => jsonResponse(200, { items, truncated }));
  /** The links that were asked for: those of an asset, or one link alone. */
  const linkCalls = (fetchMock: Setup) =>
    fetchMock.mock.calls.map(([url]) => new URL(String(url), "http://x").pathname).filter((path) => /\/links(\/|$)/.test(path));
  const openRow = async (user: ReturnType<typeof userEvent.setup>) => {
    await table();
    await user.click(opener("orders", "customer_totals"));
    return screen.getAllByRole("listitem");
  };

  test("are under the step that a person linked, as they were typed", async () => {
    const user = userEvent.setup();
    const fetchMock = setup(linked(), [answered([derived(1, "total", "items_total", "**x** <b>bold</b>")])]);
    renderPage();
    const steps = await openRow(user);
    expect(await within(steps[0]).findByText("**x** <b>bold</b>")).toBeInTheDocument();
    expect(within(steps[0]).getByText("Note (total to items_total)")).toBeInTheDocument();
    expect(steps[0].querySelector("b, strong")).toBeNull();
    // A note is no step of its own, and a step of the database says nothing about notes.
    expect(screen.getAllByRole("listitem")).toHaveLength(2);
    expect(within(steps[1]).queryByText(/note/i)).not.toBeInTheDocument();
    expect(linkCalls(fetchMock)).toEqual(["/api/v1/assets/3/links"]);
  });

  test("are asked for by the open row only, once, and not for a step of the database alone", async () => {
    const user = userEvent.setup();
    const fetchMock = setup(linked(), [answered([derived(1, "total", "items_total", "why")])]);
    renderPage();
    await table();
    expect(linkCalls(fetchMock)).toEqual([]);
    await openRow(user);
    await screen.findByText("why");
    await user.click(opener("orders", "customer_totals"));
    await user.click(opener("orders", "customer_totals"));
    expect(screen.getByText("why")).toBeInTheDocument();
    expect(linkCalls(fetchMock)).toEqual(["/api/v1/assets/3/links"]);
  });

  test("of a path that only the database declares ask nothing", async () => {
    const user = userEvent.setup();
    const fetchMock = setup();
    renderPage();
    await openRow(user);
    expect(linkCalls(fetchMock)).toEqual([]);
    expect(screen.queryByText("No note.")).not.toBeInTheDocument();
  });

  test("say that there is none", async () => {
    const user = userEvent.setup();
    setup(linked(), [answered([derived(1, "total", "items_total", null)])]);
    renderPage();
    const steps = await openRow(user);
    expect(await within(steps[0]).findByText("No note.")).toBeInTheDocument();
  });

  test("are five at most, and say how many more the picture has", async () => {
    const user = userEvent.setup();
    setup(linked(), [answered([1, 2, 3, 4, 5, 6, 7].map((n) => derived(n, `from_${n}`, `to_${n}`, `note ${n}`)))]);
    renderPage();
    const steps = await openRow(user);
    expect(await within(steps[0]).findByText("note 5")).toBeInTheDocument();
    expect(within(steps[0]).queryByText("note 6")).not.toBeInTheDocument();
    expect(within(steps[0]).getByText("More notes, in the picture: 2")).toBeInTheDocument();
  });

  test("say that one may be missing where not every link was read, and not that there is none", async () => {
    const user = userEvent.setup();
    setup(linked(), [answered([], true)]);
    renderPage();
    const steps = await openRow(user);
    expect(
      await within(steps[0]).findByText(
        "shop.public.order_totals has more links than are read at once, so a note may be missing here.",
      ),
    ).toBeInTheDocument();
    expect(within(steps[0]).queryByText("No note.")).not.toBeInTheDocument();
  });

  test("that cannot be read are said to be so, and the row keeps the rest", async () => {
    const user = userEvent.setup();
    setup(linked(), [linksOf(3, () => jsonResponse(500, {}))]);
    renderPage();
    const steps = await openRow(user);
    expect(await within(steps[0]).findByText("The notes of this step could not be read.")).toBeInTheDocument();
    expect(steps[0]).toHaveTextContent("shop.public.orders to shop.public.order_totals");
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Show in the picture" })).toBeInTheDocument();
  });

  test("at the level of columns are those of the two columns, read from the result", async () => {
    const user = userEvent.setup();
    const answer = lineagePaths({
      level: "COLUMN",
      tables: [
        lineageTable({ id: 1, name: "orders", columns: [lineageColumn({ id: 101, name: "total" })] }),
        lineageTable({ id: 3, name: "order_totals", columns: [lineageColumn({ id: 301, name: "items_total" })] }),
      ],
      steps: [lineagePathStep(101, 301, { tableLinks: 0, columnLinks: 1, provenances: ["AGENT"] })],
      paths: [lineagePath([101, 301])],
    });
    const fetchMock = setup(answer, [linksOf(301, () => jsonResponse(200, { items: [derived(1, "total", "items_total", "summed")], truncated: false }))]);
    renderPage("/lineage?view=paths&level=COLUMN");
    await table();
    await user.click(opener("orders.total", "order_totals.items_total"));
    expect(await screen.findByText("summed")).toBeInTheDocument();
    expect(linkCalls(fetchMock)).toEqual(["/api/v1/assets/301/links"]);
  });
});

describe("the list of paths narrowed to what there is to check", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  const gdpr = classificationRef();
  /** Only the step from `order_items` is to check, so one of the two paths has something and the other has nothing. */
  const oneFlagged = (overrides: Partial<LineagePaths> = {}) => {
    const shop = shopLineagePaths();
    return shopLineagePaths({
      classifications: [gdpr],
      steps: shop.steps.map((step) => (step.fromId === 2 ? { ...step, toCheck: [1] } : step)),
      ...overrides,
    });
  };
  const onlySwitch = () => screen.getByRole("switch", { name: "Only with something to check" });
  const narrowedRoute = "/lineage?view=paths&toCheckOnly=true";
  const UNLISTED = "Paths that are not listed were not looked at. The page “Results to check” has every result.";

  test("with the switch on, only the paths with something to check are listed, and a line says how many of the listed", async () => {
    const fetchMock = setup(oneFlagged());
    renderPage(narrowedRoute);
    await table();
    expect(onlySwitch()).toBeChecked();
    expect(opener("order_items", "customer_totals")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Steps from shop.public.orders to shop.public.customer_totals" })).not.toBeInTheDocument();
    const line = screen.getByText("Paths with something to check: 1 of the 2 listed.");
    expect(line).toHaveAttribute("role", "status");
    // The browser narrows what it was given: the request says nothing of it.
    expect(asked(fetchMock)).toEqual([{ level: "TABLE" }]);
  });

  test("every listed path is shown until the switch is pressed, and pressing it says so in the address only", async () => {
    const user = userEvent.setup();
    const fetchMock = setup(oneFlagged());
    renderPage();
    await table();
    expect(onlySwitch()).not.toBeChecked();
    expect(opener("orders", "customer_totals")).toBeInTheDocument();
    expect(screen.queryByText(/^Paths with something to check/)).not.toBeInTheDocument();

    await user.click(onlySwitch());
    expect(address().get("toCheckOnly")).toBe("true");
    expect(screen.queryByRole("button", { name: "Steps from shop.public.orders to shop.public.customer_totals" })).not.toBeInTheDocument();

    await user.click(onlySwitch());
    expect(address().has("toCheckOnly")).toBe(false);
    expect(opener("orders", "customer_totals")).toBeInTheDocument();
    expect(asked(fetchMock)).toEqual([{ level: "TABLE" }]);
  });

  test("a narrowed list that was cut says that what is not listed was not looked at", async () => {
    setup(oneFlagged({ truncated: true }));
    renderPage(narrowedRoute);
    await table();
    expect(screen.getByText(/^Paths with something to check:/)).toHaveTextContent(
      `Paths with something to check: 1 of the 2 listed. ${UNLISTED}`,
    );
  });

  test.each([
    ["whole", false],
    ["cut", true],
  ])("with nothing to check on any path of a %s list, a sentence stands in place of the table", async (_, truncated) => {
    setup(shopLineagePaths({ truncated }));
    renderPage(narrowedRoute);
    const none = await screen.findByText(/^No listed path has anything to check/);
    expect(none).toHaveAttribute("role", "status");
    expect(none.textContent).toBe(`No listed path has anything to check (paths listed: 2).${truncated ? ` ${UNLISTED}` : ""}`);
    expect(screen.queryByRole("table")).not.toBeInTheDocument();
    // The switch is still there to be turned off.
    expect(onlySwitch()).toBeEnabled();
  });

  test("an answer that could not tell what is to check is not narrowed, and says why", async () => {
    setup(shopLineagePaths({ checksLeftOut: true }));
    renderPage(narrowedRoute);
    await table();
    expect(opener("orders", "customer_totals")).toBeInTheDocument();
    expect(opener("order_items", "customer_totals")).toBeInTheDocument();
    expect(onlySwitch()).toBeChecked();
    expect(onlySwitch()).toBeEnabled();
    expect(screen.getByText("The list is not narrowed: it is not known what is to check.")).toBeInTheDocument();
    expect(screen.queryByText(/^Paths with something to check|^No listed path/)).not.toBeInTheDocument();
  });
});
