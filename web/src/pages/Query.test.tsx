import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import Query from "./Query";
import { asset, column, page } from "../test/assetFixtures";
import { classificationRef } from "../test/databaseFixtures";
import { savedQuery, vocabulary } from "../test/graphFixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { renderWithProviders } from "../test/render";
import { showSuccessToast } from "../utils/toast";

vi.mock("../utils/toast", () => ({ showSuccessToast: vi.fn() }));

// The real CodeMirror editor has its own test; here a textarea stands in so typing and Mod-Enter are plain events.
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

const QUERY = "MATCH (t:Table) RETURN t";
const gdpr = classificationRef();
const invoices = asset({ id: 10, name: "invoices", description: "All invoices", classifications: [gdpr] });
const email = column({ id: 20, name: "email", dataType: "varchar(200)" });

const bodyOf = (call: unknown[]) => JSON.parse(String((call[1] as RequestInit).body)) as Record<string, unknown>;
const callsTo = (fetchMock: ReturnType<typeof setup>, method: string, path: string) =>
  fetchMock.mock.calls.filter(([url, init]) => String(url).split("?")[0] === path && ((init as RequestInit | undefined)?.method ?? "GET") === method);

function setup(extra: MockRoute[] = []) {
  const fetchMock = mockFetch([
    ...extra,
    { match: "/api/v1/query/vocabulary", respond: { status: 200, body: vocabulary() } },
    { match: "/api/v1/query/check", method: "POST", respond: { status: 200, body: { valid: true, diagnostics: [] } } },
    { match: "/api/v1/query", method: "POST", respond: () => jsonResponse(200, page([invoices, email])) },
    { match: "/api/v1/saved-queries", respond: { status: 200, body: page([savedQuery(), savedQuery({ id: 2, name: "Shared one", visibility: "PUBLIC", createdBy: 8, createdByName: "Bob", query: "MATCH (t:Table) RETURN t" })]) } },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}

async function typeQuery(text: string) {
  const user = userEvent.setup();
  await user.type(screen.getByRole("textbox", { name: "Catalog query" }), text, { skipClick: false });
  return user;
}

describe("Query page", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
    localStorage.setItem("hypatia.auth.userId", "7");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.clearAllMocks();
  });

  test("runs the query and shows the assets with place, type, classifications and description", async () => {
    const fetchMock = setup();
    renderWithProviders(<Query />);
    expect(screen.getByText("Run a query to see the assets it returns.")).toBeInTheDocument();
    const user = await typeQuery("MATCH (t) RETURN t");
    await user.click(screen.getByRole("button", { name: "Run" }));

    const table = await screen.findByRole("table", { name: "Query results" });
    const row = within(table).getByText("invoices").closest("tr")!;
    expect(within(row).getByText("billing / public")).toBeInTheDocument();
    expect(within(row).getByText("Table")).toBeInTheDocument();
    expect(within(row).getByText(gdpr.name)).toBeInTheDocument();
    expect(within(row).getByText("All invoices")).toBeInTheDocument();
    const columnRow = within(table).getByText("email").closest("tr")!;
    expect(within(columnRow).getByText("billing / public / invoices")).toBeInTheDocument();
    expect(within(columnRow).getByText("varchar(200)")).toBeInTheDocument();
    expect(bodyOf(callsTo(fetchMock, "POST", "/api/v1/query")[0])).toEqual({ query: "MATCH (t) RETURN t", page: 1, pageSize: 20 });
  });

  test("Mod-Enter runs too, and a blank query cannot be run", async () => {
    const fetchMock = setup();
    renderWithProviders(<Query />);
    expect(screen.getByRole("button", { name: "Run" })).toBeDisabled();
    const user = await typeQuery("MATCH (t) RETURN t");
    await user.keyboard("{Control>}{Enter}{/Control}");
    await screen.findByRole("table", { name: "Query results" });
    expect(callsTo(fetchMock, "POST", "/api/v1/query")).toHaveLength(1);
  });

  test("says so when nothing matches", async () => {
    setup([{ match: "/api/v1/query", method: "POST", respond: { status: 200, body: page([]) } }]);
    renderWithProviders(<Query />);
    const user = await typeQuery("MATCH (t) RETURN t");
    await user.click(screen.getByRole("button", { name: "Run" }));
    expect(await screen.findByText("No asset matches this query.")).toBeInTheDocument();
  });

  test("a refused query shows its diagnostics as text and in the editor, not as a failure alert", async () => {
    setup([
      {
        match: "/api/v1/query",
        method: "POST",
        respond: {
          status: 400,
          body: { title: "Bad", status: 400, diagnostics: [{ code: "UNKNOWN_LABEL", message: "Unknown label Tabel", line: 1, column: 10 }] },
        },
      },
    ]);
    renderWithProviders(<Query />);
    const user = await typeQuery("MATCH (t:Tabel) RETURN t");
    await user.click(screen.getByRole("button", { name: "Run" }));

    const list = await screen.findByRole("list", { name: "Diagnostics" });
    expect(within(list).getByText("Unknown label Tabel")).toBeInTheDocument();
    expect(within(list).getByText("Line 1, column 10")).toBeInTheDocument();
    expect(screen.getByRole("textbox", { name: "Catalog query" })).toHaveAttribute("data-diagnostics", "1");
    expect(screen.queryByText("The query could not be run")).not.toBeInTheDocument();
  });

  test("any other failure is a red alert with the status", async () => {
    setup([{ match: "/api/v1/query", method: "POST", respond: { status: 500, body: { title: "Boom", status: 500 } } }]);
    renderWithProviders(<Query />);
    const user = await typeQuery("MATCH (t) RETURN t");
    await user.click(screen.getByRole("button", { name: "Run" }));
    expect(await screen.findByText("Load failed (500)")).toBeInTheDocument();
    expect(screen.getByText("The query could not be run")).toBeInTheDocument();
  });

  test("the live check sends the debounced text and shows what it finds", async () => {
    const fetchMock = setup([
      {
        match: "/api/v1/query/check",
        method: "POST",
        respond: { status: 200, body: { valid: false, diagnostics: [{ code: "SYNTAX", message: "Expected RETURN", line: 1, column: 8 }] } },
      },
    ]);
    renderWithProviders(<Query />);
    await typeQuery("MATCH (t)");
    expect(await screen.findByText("Expected RETURN")).toBeInTheDocument();
    expect(bodyOf(callsTo(fetchMock, "POST", "/api/v1/query/check").at(-1)!)).toEqual({ query: "MATCH (t)" });
    expect(callsTo(fetchMock, "POST", "/api/v1/query")).toHaveLength(0);
  });

  test("Show as graph links to the graph with the query", async () => {
    setup();
    renderWithProviders(<Query />);
    expect(screen.getByRole("button", { name: "Show as graph" })).toBeDisabled();
    await typeQuery("MATCH (t) RETURN t");
    expect(screen.getByRole("link", { name: "Show as graph" })).toHaveAttribute("href", `/graph?query=${encodeURIComponent("MATCH (t) RETURN t")}`);
  });

  test("a second page is requested with its number", async () => {
    const fetchMock = setup([{ match: "/api/v1/query", method: "POST", respond: () => jsonResponse(200, { items: [invoices], page: 1, pageSize: 20, total: 45 }) }]);
    renderWithProviders(<Query />);
    const user = await typeQuery("MATCH (t) RETURN t");
    await user.click(screen.getByRole("button", { name: "Run" }));
    await screen.findByText("45 total");
    await user.click(screen.getByRole("button", { name: "2" }));
    await waitFor(() => expect(bodyOf(callsTo(fetchMock, "POST", "/api/v1/query").at(-1)!)).toMatchObject({ page: 2 }));
  });

  describe("reference", () => {
    test("is built from the vocabulary and an example loads into the editor", async () => {
      setup();
      renderWithProviders(<Query />);
      const user = userEvent.setup();
      await user.click(screen.getByRole("button", { name: /Language reference/ }));
      expect(await screen.findByText("A table has columns")).toBeInTheDocument();
      expect(screen.getByText("byteLength")).toBeInTheDocument();
      expect(screen.getByText("The table name", { exact: false })).toBeInTheDocument();
      await user.click(screen.getByRole("button", { name: /^wide columns/ }));
      expect(screen.getByRole("textbox", { name: "Catalog query" })).toHaveValue("MATCH (c:Column) WHERE c.byteLength > 100 RETURN c");
    });

    test("a long list of values shows its first twenty", async () => {
      const full = vocabulary();
      const keys = Array.from({ length: 21 }, (_, i) => `team-${i + 1}`);
      const owner = { name: "owner", type: "STRING" as const, description: "The owner", values: keys };
      const labels = full.labels.map((label, i) => (i === 0 ? { ...label, properties: [...label.properties, owner] } : label));
      setup([{ match: "/api/v1/query/vocabulary", respond: { status: 200, body: { ...full, labels } } }]);
      renderWithProviders(<Query />);
      await userEvent.setup().click(screen.getByRole("button", { name: /Language reference/ }));
      expect(await screen.findByText(/team-1, .*team-20, …\)/)).toBeInTheDocument();
      expect(screen.queryByText(/team-21/)).not.toBeInTheDocument();
    });

    test("a vocabulary that cannot be loaded says so", async () => {
      setup([{ match: "/api/v1/query/vocabulary", respond: { status: 500, body: { title: "Boom", status: 500 } } }]);
      renderWithProviders(<Query />);
      await userEvent.setup().click(screen.getByRole("button", { name: /Language reference/ }));
      expect(await screen.findByText("The reference could not be loaded")).toBeInTheDocument();
    });
  });

  describe("saved queries", () => {
    async function pick(user: ReturnType<typeof userEvent.setup>, name: string) {
      await user.click(await screen.findByRole("combobox", { name: "Saved queries" }));
      await user.click(await screen.findByRole("option", { name }));
    }

    test("picking one loads its text; one's own can be changed, somebody else's cannot", async () => {
      setup();
      renderWithProviders(<Query />);
      const user = userEvent.setup();
      await pick(user, "Wide columns");
      expect(screen.getByRole("textbox", { name: "Catalog query" })).toHaveValue("MATCH (c:Column) RETURN c");
      expect(screen.getByRole("button", { name: "Rename or share" })).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Delete" })).toBeInTheDocument();

      await pick(user, "Shared one (Bob)");
      expect(screen.queryByRole("button", { name: "Rename or share" })).not.toBeInTheDocument();
      expect(screen.queryByRole("button", { name: "Delete" })).not.toBeInTheDocument();
      expect(screen.getByText("Saved by Bob. Only they can change it.")).toBeInTheDocument();
    });

    test("every saved query is offered, not only the first page: the endpoint has no text filter", async () => {
      const all = Array.from({ length: 130 }, (_, index) => savedQuery({ id: 100 + index, name: `q${String(index).padStart(3, "0")}` }));
      const fetchMock = setup([
        {
          match: "/api/v1/saved-queries",
          respond: (url) => {
            const params = new URL(url, "http://x").searchParams;
            const from = (Number(params.get("page")) - 1) * Number(params.get("pageSize"));
            return jsonResponse(200, { items: all.slice(from, from + Number(params.get("pageSize"))), page: Number(params.get("page")), pageSize: 100, total: all.length });
          },
        },
      ]);
      renderWithProviders(<Query />);
      const user = userEvent.setup();
      await user.click(await screen.findByRole("combobox", { name: "Saved queries" }));
      await user.type(screen.getByRole("combobox", { name: "Saved queries" }), "q129");
      expect(await screen.findByRole("option", { name: "q129" })).toBeInTheDocument();
      expect(callsTo(fetchMock, "GET", "/api/v1/saved-queries").map(([url]) => new URL(String(url), "http://x").searchParams.get("page"))).toEqual(["1", "2"]);
    });

    test("closing the save dialog returns the focus to its button, and the next opening starts empty", async () => {
      setup();
      renderWithProviders(<Query />);
      const user = await typeQuery(QUERY);
      const open = screen.getByRole("button", { name: "Save as new" });
      await user.click(open);
      let dialog = await screen.findByRole("dialog", { name: "Save as new" });
      await user.type(within(dialog).getByRole("textbox", { name: /Name/ }), "Left over");
      await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
      await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
      await waitFor(() => expect(open).toHaveFocus());
      await user.click(open);
      dialog = await screen.findByRole("dialog", { name: "Save as new" });
      expect(within(dialog).getByRole("textbox", { name: /Name/ })).toHaveValue("");
    });

    test("saving the editor's text as a new query sends name, visibility and text", async () => {
      const created = savedQuery({ id: 3, name: "Mine now", visibility: "PUBLIC", query: QUERY });
      const fetchMock = setup([{ match: "/api/v1/saved-queries", method: "POST", respond: { status: 201, body: created } }]);
      renderWithProviders(<Query />);
      const user = await typeQuery(QUERY);
      await user.click(screen.getByRole("button", { name: "Save as new" }));
      const dialog = await screen.findByRole("dialog", { name: "Save as new" });
      await user.type(within(dialog).getByRole("textbox", { name: /Name/ }), "Mine now");
      await user.click(within(dialog).getByText("Everyone"));
      await user.click(within(dialog).getByRole("button", { name: "Save" }));

      await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
      expect(bodyOf(callsTo(fetchMock, "POST", "/api/v1/saved-queries")[0])).toEqual({ name: "Mine now", visibility: "PUBLIC", query: QUERY });
      expect(showSuccessToast).toHaveBeenCalledWith("Query saved");
    });

    test("a taken name keeps the dialog open with the reason", async () => {
      setup([{ match: "/api/v1/saved-queries", method: "POST", respond: { status: 409, body: { title: "Conflict", status: 409 } } }]);
      renderWithProviders(<Query />);
      const user = await typeQuery(QUERY);
      await user.click(screen.getByRole("button", { name: "Save as new" }));
      const dialog = await screen.findByRole("dialog");
      await user.type(within(dialog).getByRole("textbox", { name: /Name/ }), "Wide columns");
      await user.click(within(dialog).getByRole("button", { name: "Save" }));
      expect(await within(dialog).findByText("You already have a saved query with this name.")).toBeInTheDocument();
    });

    test("Save changes writes the edited text back under the same name", async () => {
      const fetchMock = setup([{ match: "/api/v1/saved-queries/1", method: "PUT", respond: new Response(null, { status: 204 }) }]);
      renderWithProviders(<Query />);
      const user = userEvent.setup();
      await pick(user, "Wide columns");
      expect(screen.getByRole("button", { name: "Save changes" })).toBeDisabled();
      await user.type(screen.getByRole("textbox", { name: "Catalog query" }), " LIMIT 5");
      expect(screen.getByText("Modified")).toBeInTheDocument();
      await user.click(screen.getByRole("button", { name: "Save changes" }));
      await waitFor(() => expect(callsTo(fetchMock, "PUT", "/api/v1/saved-queries/1")).toHaveLength(1));
      expect(bodyOf(callsTo(fetchMock, "PUT", "/api/v1/saved-queries/1")[0])).toEqual({
        name: "Wide columns",
        visibility: "PRIVATE",
        query: "MATCH (c:Column) RETURN c LIMIT 5",
      });
    });

    test("renaming and sharing keeps the saved text, not the editor's", async () => {
      const fetchMock = setup([{ match: "/api/v1/saved-queries/1", method: "PUT", respond: new Response(null, { status: 204 }) }]);
      renderWithProviders(<Query />);
      const user = userEvent.setup();
      await pick(user, "Wide columns");
      await user.type(screen.getByRole("textbox", { name: "Catalog query" }), " LIMIT 5");
      await user.click(screen.getByRole("button", { name: "Rename or share" }));
      const dialog = await screen.findByRole("dialog");
      const name = within(dialog).getByRole("textbox", { name: /Name/ });
      await user.clear(name);
      await user.type(name, "Renamed");
      await user.click(within(dialog).getByText("Everyone"));
      await user.click(within(dialog).getByRole("button", { name: "Save" }));
      await waitFor(() => expect(callsTo(fetchMock, "PUT", "/api/v1/saved-queries/1")).toHaveLength(1));
      expect(bodyOf(callsTo(fetchMock, "PUT", "/api/v1/saved-queries/1")[0])).toEqual({
        name: "Renamed",
        visibility: "PUBLIC",
        query: "MATCH (c:Column) RETURN c",
      });
    });

    test("deleting asks first, then removes it and drops the selection", async () => {
      const fetchMock = setup([{ match: "/api/v1/saved-queries/1", method: "DELETE", respond: new Response(null, { status: 204 }) }]);
      renderWithProviders(<Query />);
      const user = userEvent.setup();
      await pick(user, "Wide columns");
      await user.click(screen.getByRole("button", { name: "Delete" }));
      const dialog = await screen.findByRole("dialog", { name: "Delete this saved query?" });
      expect(callsTo(fetchMock, "DELETE", "/api/v1/saved-queries/1")).toHaveLength(0);
      await user.click(within(dialog).getByRole("button", { name: "Delete" }));
      await waitFor(() => expect(callsTo(fetchMock, "DELETE", "/api/v1/saved-queries/1")).toHaveLength(1));
      await waitFor(() => expect(screen.queryByRole("button", { name: "Rename or share" })).not.toBeInTheDocument());
    });

    test("a list that cannot be loaded says so", async () => {
      setup([{ match: "/api/v1/saved-queries", respond: { status: 500, body: { title: "Boom", status: 500 } } }]);
      renderWithProviders(<Query />);
      expect(await screen.findByText("Saved queries could not be loaded")).toBeInTheDocument();
    });
  });
});

describe("Query page, building a query", () => {
  afterEach(() => vi.unstubAllGlobals());

  test("puts the built query into the editor, where it can be changed and run", async () => {
    setup();
    renderWithProviders(<Query />);
    const user = userEvent.setup();
    await user.click(screen.getByRole("button", { name: "Build a query" }));
    await user.click(await screen.findByRole("combobox", { name: "Find" }));
    await user.click(await screen.findByRole("option", { name: "Columns" }));
    await user.click(screen.getByRole("button", { name: "Use this query" }));
    await waitFor(() => expect(screen.getByRole("textbox", { name: "Catalog query" })).toHaveValue("MATCH (a:Column)\nRETURN a"));

    // The next question starts from an empty form, which says what it will replace.
    await user.click(screen.getByRole("button", { name: "Build a query" }));
    expect(await screen.findByRole("combobox", { name: "Find" })).toHaveValue("");
    expect(screen.getByText(/replaces the text in the editor/)).toBeInTheDocument();
  });
});
