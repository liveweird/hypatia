import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor } from "@testing-library/react";
import AssetSuggestionsBelow from "./AssetSuggestionsBelow";
import { asset, page, ref } from "../test/assetFixtures";
import { jsonResponse, mockFetch } from "../test/http";
import { renderWithProviders } from "../test/render";
import { suggestion } from "../test/suggestionFixtures";

const settle = () => new Promise((resolve) => setTimeout(resolve, 30));
const table = asset();
const schema = asset({ id: 5, kind: "SCHEMA", name: "public", path: "billing.public", tableType: null });
const database = asset({ id: 1, kind: "DATABASE", name: "billing", path: "billing", tableType: null, databaseId: 1 });
const aboutTable = suggestion({ id: 1, asset: ref({ id: 10, kind: "TABLE", name: "invoices", path: "billing.public.invoices", tableId: null }) });

/** `below` is the total of the scoped count; `own` the rows the asset's own query finds. */
function setup(below: number, own: ReturnType<typeof suggestion>[] = [], ownTotal = own.length) {
  const fetchMock = mockFetch([
    {
      match: /^\/api\/v1\/suggestions\?/,
      respond: (url) => {
        const params = new URL(url, "http://x").searchParams;
        return params.has("assetId") ? jsonResponse(200, page(own, ownTotal)) : jsonResponse(200, { items: [], page: 1, pageSize: 1, total: below });
      },
    },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}
const countParams = (fetchMock: ReturnType<typeof setup>) =>
  new URL(fetchMock.mock.calls.map(([url]) => String(url)).find((url) => !url.includes("assetId")) ?? "", "http://x").searchParams;

describe("AssetSuggestionsBelow", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("a table says how many wait for its columns, not counting its own, and leads to the list narrowed to it", async () => {
    const user = userEvent.setup();
    localStorage.setItem("hypatia.viewSettings.suggestions.filter.kind", JSON.stringify("LINK"));
    const fetchMock = setup(5, [aboutTable]);
    renderWithProviders(<AssetSuggestionsBelow asset={table} />);
    expect(await screen.findByText("4 suggestions are waiting for the columns of this table.")).toBeInTheDocument();
    const params = countParams(fetchMock);
    expect(params.get("tableId")).toBe("10");
    expect(params.get("status")).toBe("PENDING");
    expect(params.get("pageSize")).toBe("1");
    // An address that says exactly this (the id only: a name is the API's to say), so it opens in a new tab and for anybody; the click
    // writes nothing, what the person remembers there stays.
    const review = screen.getByRole("link", { name: "Review" });
    expect(review).toHaveAttribute("href", "/suggestions?tableId=10");
    await user.click(review);
    expect(localStorage.getItem("hypatia.viewSettings.suggestions.filter.kind")).toBe(JSON.stringify("LINK"));
    expect(localStorage.getItem("hypatia.viewSettings.suggestions.filter.table")).toBeNull();
  });

  test("a link from one of the columns to the table itself is the card's, and is not counted again", async () => {
    const fromColumn = suggestion({
      id: 3,
      kind: "LINK",
      action: "ADD",
      linkKind: "REFERENCES",
      asset: ref({ id: 20, name: "customer_id", path: "billing.public.orders.customer_id", tableId: 10 }),
      target: ref({ id: 10, kind: "TABLE", name: "invoices", path: "billing.public.invoices", tableId: null }),
    });
    const fromElsewhere = suggestion({
      id: 4,
      kind: "LINK",
      action: "ADD",
      linkKind: "REFERENCES",
      asset: ref({ id: 70, name: "x", path: "billing.public.other.x", tableId: 99 }),
      target: ref({ id: 10, kind: "TABLE", name: "invoices", path: "billing.public.invoices", tableId: null }),
    });
    // The table's list finds the table's own row, the link from its column and one more column's row: 3. The link from elsewhere ends
    // at the table and is the card's alone, which the list does not find.
    setup(3, [aboutTable, fromColumn, fromElsewhere]);
    renderWithProviders(<AssetSuggestionsBelow asset={table} />);
    expect(await screen.findByText("1 suggestion is waiting for the columns of this table.")).toBeInTheDocument();
  });

  test("one suggestion is said in the singular", async () => {
    setup(1);
    renderWithProviders(<AssetSuggestionsBelow asset={table} />);
    expect(await screen.findByText("1 suggestion is waiting for the columns of this table.")).toBeInTheDocument();
  });

  test("nothing is said when only the table's own wait, or when nothing does", async () => {
    setup(1, [aboutTable]);
    const only = renderWithProviders(<AssetSuggestionsBelow asset={table} />);
    await settle();
    expect(screen.queryByRole("note")).not.toBeInTheDocument();
    only.unmount();
    setup(0);
    renderWithProviders(<AssetSuggestionsBelow asset={table} />);
    await settle();
    expect(screen.queryByRole("note")).not.toBeInTheDocument();
  });

  test("nothing is said when the card could not list all of the asset's own, or when a request fails", async () => {
    setup(30, [aboutTable], 25);
    const cut = renderWithProviders(<AssetSuggestionsBelow asset={table} />);
    await settle();
    expect(screen.queryByRole("note")).not.toBeInTheDocument();
    cut.unmount();
    vi.stubGlobal("fetch", mockFetch([{ match: /^\/api\/v1\/suggestions\?/, respond: { status: 500, body: { title: "Boom" } } }]));
    renderWithProviders(<AssetSuggestionsBelow asset={table} />);
    await settle();
    expect(screen.queryByRole("note")).not.toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("an asset that is gone from its database, and a column, ask nothing", async () => {
    const fetchMock = setup(3);
    renderWithProviders(<AssetSuggestionsBelow asset={asset({ state: "REMOVED" })} />);
    renderWithProviders(<AssetSuggestionsBelow asset={asset({ kind: "COLUMN", tableId: 10 })} />);
    await settle();
    expect(fetchMock.mock.calls.filter(([url]) => !String(url).includes("assetId"))).toHaveLength(0);
  });

  test("a database says it for what is in it, not counting what is about itself", async () => {
    const user = userEvent.setup();
    const about = suggestion({ id: 9, asset: ref({ id: 100, kind: "DATABASE", name: "billing", path: "billing", databaseId: 1, schemaId: null, tableId: null }) });
    const fetchMock = setup(3, [about]);
    renderWithProviders(<AssetSuggestionsBelow asset={asset({ id: 100, kind: "DATABASE", name: "billing", path: "billing", tableType: null, databaseId: 1 })} />);
    expect(await screen.findByText("2 suggestions are waiting for what is in this database.")).toBeInTheDocument();
    expect(countParams(fetchMock).get("databaseId")).toBe("1");
    const review = screen.getByRole("link", { name: "Review" });
    expect(review).toHaveAttribute("href", "/suggestions?databaseId=1");
    await user.click(review);
    expect(localStorage.getItem("hypatia.viewSettings.suggestions.filter.databaseId")).toBeNull();
  });

  test("a schema and a database say it for what is in them", async () => {
    const user = userEvent.setup();
    const schemaMock = setup(3, [suggestion({ id: 2, asset: ref({ id: 5, kind: "SCHEMA", name: "public", path: "billing.public", tableId: null }) })]);
    const first = renderWithProviders(<AssetSuggestionsBelow asset={schema} />);
    expect(await screen.findByText("2 suggestions are waiting for the tables and columns in this schema.")).toBeInTheDocument();
    expect(countParams(schemaMock).get("schemaId")).toBe("5");
    const review = screen.getByRole("link", { name: "Review" });
    expect(review).toHaveAttribute("href", "/suggestions?databaseId=1&schemaId=5");
    await user.click(review);
    expect(localStorage.getItem("hypatia.viewSettings.suggestions.filter.schemaId")).toBeNull();
    first.unmount();

    const databaseMock = setup(7);
    renderWithProviders(<AssetSuggestionsBelow asset={database} />);
    expect(await screen.findByText("7 suggestions are waiting for what is in this database.")).toBeInTheDocument();
    await waitFor(() => expect(countParams(databaseMock).get("databaseId")).toBe("1"));
  });
});
