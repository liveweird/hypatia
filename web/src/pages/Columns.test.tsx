import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import Columns from "./Columns";
import { column, inheritedOwner, ownerEntry, page } from "../test/assetFixtures";
import { classificationRef } from "../test/databaseFixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { renderWithProviders } from "../test/render";

function setup(extra: MockRoute[] = []) {
  const fetchMock = mockFetch([
    ...extra,
    {
      match: "/api/v1/assets",
      respond: () =>
        jsonResponse(
          200,
          page([
            column({
              inPrimaryKey: true,
              inIndex: true,
              nullable: false,
              origin: "MANUAL_INPUT",
              classifications: [classificationRef()],
              inheritedOwner: inheritedOwner(),
            }),
            column({ id: 21, name: "note", dataType: "text", byteLength: null, nullable: null, comment: "Free text" }),
          ]),
        ),
    },
    { match: "/api/v1/databases", respond: { status: 200, body: page([]) } },
    { match: "/api/v1/classifications", respond: { status: 200, body: { items: [] } } },
    { match: "/api/v1/owners", respond: { status: 200, body: { items: [ownerEntry()] } } },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}
const lastParams = (fetchMock: ReturnType<typeof setup>) =>
  new URL(fetchMock.mock.calls.map(([url]) => String(url)).filter((url) => url.startsWith("/api/v1/assets?")).at(-1) ?? "", "http://x")
    .searchParams;

describe("Columns page", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  test("lists columns with their place, type, key marks, origin and the database comment as description", async () => {
    const fetchMock = setup();
    renderWithProviders(<Columns />, { route: "/columns" });
    await screen.findByText("email");
    const row = screen.getByText("email").closest("tr")!;
    expect(within(row).getByText("billing / public / invoices")).toBeInTheDocument();
    expect(within(row).getByText("varchar(200)")).toBeInTheDocument();
    expect(within(row).getByText("800")).toBeInTheDocument();
    expect(within(row).getByText("No")).toBeInTheDocument();
    expect(within(row).getByText("Primary")).toBeInTheDocument();
    // A primary key is an index already.
    expect(within(row).queryByText("Indexed")).not.toBeInTheDocument();
    expect(within(row).getByText("Manual input")).toBeInTheDocument();
    expect(within(screen.getByText("note").closest("tr")!).getByText("Free text")).toBeInTheDocument();
    expect(lastParams(fetchMock).get("kind")).toBe("COLUMN");
  });

  test("columns show no owner column and offer no owner to set, but can be filtered by one", async () => {
    const user = userEvent.setup();
    const fetchMock = setup();
    renderWithProviders(<Columns />, { route: "/columns" });
    await screen.findByText("email");
    expect(screen.queryByRole("columnheader", { name: "Owner" })).not.toBeInTheDocument();
    expect(screen.queryByText("Payments squad")).not.toBeInTheDocument();
    await user.click(screen.getByRole("checkbox", { name: "Select email" }));
    expect(screen.getByRole("button", { name: "Set origin" })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Set the owner" })).not.toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: /Filters/ }));
    await user.click(screen.getByRole("combobox", { name: "Owner" }));
    await user.click(await screen.findByRole("option", { name: "Payments squad" }));
    await waitFor(() => expect(lastParams(fetchMock).getAll("owner")).toEqual(["payments"]));
  });

  test("an empty list says there are no columns yet, and with a filter set that nothing matches it", async () => {
    const empty = () =>
      vi.stubGlobal(
        "fetch",
        mockFetch([
          { match: "/api/v1/assets", respond: { status: 200, body: page([]) } },
          { match: "/api/v1/databases", respond: { status: 200, body: page([]) } },
          { match: "/api/v1/classifications", respond: { status: 200, body: { items: [] } } },
        ]),
      );
    empty();
    const first = renderWithProviders(<Columns />, { route: "/columns" });
    expect(await screen.findByText("No active columns.")).toBeInTheDocument();
    first.unmount();

    localStorage.setItem("hypatia.viewSettings.columns.filter.dataType", JSON.stringify("zed"));
    empty();
    renderWithProviders(<Columns />, { route: "/columns" });
    expect(await screen.findByText("No columns match these filters.")).toBeInTheDocument();
    expect(screen.queryByText("No active columns.")).not.toBeInTheDocument();
  });

  test("the data type and link filters are sent as dataType and linked", async () => {
    const user = userEvent.setup();
    const fetchMock = setup();
    renderWithProviders(<Columns />, { route: "/columns" });
    await screen.findByText("email");
    await user.click(screen.getByRole("button", { name: /Filters/ }));
    await user.type(screen.getByRole("textbox", { name: "Data type" }), "varchar");
    await waitFor(() => expect(lastParams(fetchMock).get("dataType")).toBe("varchar"), { timeout: 2000 });
    await user.click(screen.getByRole("combobox", { name: "Has a link of kind" }));
    await user.click(await screen.findByRole("option", { name: "Duplicate" }));
    await waitFor(() => expect(lastParams(fetchMock).get("linked")).toBe("DUPLICATES"));
    await user.click(screen.getByRole("button", { name: "Clear filters" }));
    await waitFor(() => expect(lastParams(fetchMock).get("linked")).toBeNull());
    await waitFor(() => expect(lastParams(fetchMock).get("dataType")).toBeNull(), { timeout: 2000 });
  });

  test("a column with suggestions waiting says how many and leads to the suggestions about that column alone, by its address", async () => {
    localStorage.setItem("hypatia.viewSettings.suggestions.filter.table", JSON.stringify({ id: 1, label: "billing.public.other" }));
    localStorage.setItem("hypatia.viewSettings.suggestions.filter.kind", JSON.stringify("LINK"));
    const user = userEvent.setup();
    setup([{ match: "/api/v1/suggestions/counts", respond: { status: 200, body: { items: [{ assetId: 20, pending: 1 }, { assetId: 21, pending: 0 }] } } }]);
    renderWithProviders(<Columns />, { route: "/columns" });
    const link = await screen.findByRole("link", { name: /^1 suggested/ });
    expect(screen.getAllByText(/suggested/)).toHaveLength(1);
    // The id only; the address shows exactly this and what the person remembers for the suggestions list is not touched.
    expect(link).toHaveAttribute("href", "/suggestions?assetId=20");
    await user.click(link);
    expect(JSON.parse(localStorage.getItem("hypatia.viewSettings.suggestions.filter.table") ?? "null")).toEqual({ id: 1, label: "billing.public.other" });
    expect(localStorage.getItem("hypatia.viewSettings.suggestions.filter.kind")).toBe(JSON.stringify("LINK"));
    expect(localStorage.getItem("hypatia.viewSettings.suggestions.filter.asset")).toBeNull();
  });

  test("the filter of waiting suggestions asks for the columns with something waiting, and Clear filters forgets it", async () => {
    const user = userEvent.setup();
    const fetchMock = setup();
    renderWithProviders(<Columns />, { route: "/columns" });
    await screen.findByText("email");
    await user.click(screen.getByRole("button", { name: /Filters/ }));
    await user.click(screen.getByRole("combobox", { name: "Waiting suggestions" }));
    await user.click(await screen.findByRole("option", { name: "Has some" }));
    await waitFor(() => expect(lastParams(fetchMock).get("hasWaitingSuggestions")).toBe("true"));
    expect(screen.getByRole("button", { name: /Filters/ })).toHaveTextContent("1");
    await user.click(screen.getByRole("button", { name: "Clear filters" }));
    await waitFor(() => expect(lastParams(fetchMock).has("hasWaitingSuggestions")).toBe(false));
  });

  test("the text filters take at most the 200 characters the contract allows, and a longer remembered one is ignored", async () => {
    localStorage.setItem("hypatia.viewSettings.columns.filter.q", JSON.stringify("q".repeat(201)));
    localStorage.setItem("hypatia.viewSettings.columns.filter.dataType", JSON.stringify("d".repeat(201)));
    const user = userEvent.setup();
    const fetchMock = setup();
    renderWithProviders(<Columns />, { route: "/columns" });
    await screen.findByText("email");
    expect(lastParams(fetchMock).has("q")).toBe(false);
    expect(lastParams(fetchMock).has("dataType")).toBe(false);
    await user.click(screen.getByRole("button", { name: /Filters/ }));
    expect(screen.getByRole("textbox", { name: "Data type" })).toHaveAttribute("maxlength", "200");
    expect(screen.getByRole("textbox", { name: "Name or description" })).toHaveAttribute("maxlength", "200");
    expect(screen.getByRole("textbox", { name: "Name or description" })).toHaveValue("");

    // A remembered value within the limit is kept.
    localStorage.setItem("hypatia.viewSettings.columns.filter.q", JSON.stringify("q".repeat(200)));
    renderWithProviders(<Columns />, { route: "/columns" });
    await waitFor(() => expect(lastParams(fetchMock).get("q")).toBe("q".repeat(200)));
  });

  test("the table-type filter is offered for tables only", async () => {
    const user = userEvent.setup();
    setup();
    renderWithProviders(<Columns />, { route: "/columns" });
    await screen.findByText("email");
    await user.click(screen.getByRole("button", { name: /Filters/ }));
    expect(screen.queryByRole("combobox", { name: "Table type" })).not.toBeInTheDocument();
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
      localStorage.setItem("hypatia.viewSettings.columns.filter.q", JSON.stringify("zed"));
      localStorage.setItem("hypatia.viewSettings.columns.filtersOpen", "true");
      let release!: () => void;
      const unfiltered = new Promise<Response>((resolve) => {
        release = () => resolve(jsonResponse(200, page([])));
      });
      const fetchMock = serveByText((q) => (q === "zed" ? jsonResponse(200, page([])) : unfiltered));
      const user = userEvent.setup();
      renderWithProviders(<Columns />, { route: "/columns" });
      expect(await screen.findByText("No columns match these filters.")).toBeInTheDocument();

      await user.click(screen.getByRole("button", { name: "Clear text filter" }));
      expect(screen.queryByText("No active columns.")).not.toBeInTheDocument();
      await waitFor(() => expect(asked(fetchMock)).toContain(null));
      expect(screen.getByText("No columns match these filters.")).toBeInTheDocument();

      release();
      expect(await screen.findByText("No active columns.")).toBeInTheDocument();
    });

    test("a filter just typed: the empty answer of no filter stays as it was until the filtered one is there", async () => {
      localStorage.setItem("hypatia.viewSettings.columns.filtersOpen", "true");
      let release!: () => void;
      const filtered = new Promise<Response>((resolve) => {
        release = () => resolve(jsonResponse(200, page([])));
      });
      const fetchMock = serveByText((q) => (q === "zed" ? filtered : jsonResponse(200, page([]))));
      const user = userEvent.setup();
      renderWithProviders(<Columns />, { route: "/columns" });
      expect(await screen.findByText("No active columns.")).toBeInTheDocument();

      await user.type(screen.getByRole("textbox", { name: "Name or description" }), "zed");
      expect(screen.queryByText("No columns match these filters.")).not.toBeInTheDocument();
      await waitFor(() => expect(asked(fetchMock)).toContain("zed"));
      expect(screen.getByText("No active columns.")).toBeInTheDocument();

      release();
      expect(await screen.findByText("No columns match these filters.")).toBeInTheDocument();
    });
  });
});
