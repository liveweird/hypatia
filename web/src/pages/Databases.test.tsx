import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import { Route, Routes, useLocation } from "react-router-dom";
import { notifications } from "@mantine/notifications";
import Databases from "./Databases";
import { database, syncRun } from "../test/databaseFixtures";
import { jsonResponse, mockFetch } from "../test/http";
import { renderWithProviders } from "../test/render";

const TOKEN_KEY = "hypatia.auth.token";
const ROLES_KEY = "hypatia.auth.roles";

const BILLING = database();
const LEDGER = database({
  id: 2,
  name: "ledger",
  engine: "MONGODB",
  hasConnection: false,
  connection: null,
  lastSync: null,
  counts: { schemas: 1, tables: 3, columns: 20 },
});

function page(items: unknown[], total = items.length) {
  return { status: 200, body: { items, page: 1, pageSize: 20, total } };
}

function Probe() {
  const location = useLocation();
  return (
    <div data-testid="probe">
      {location.pathname}:{JSON.stringify(location.state)}
    </div>
  );
}

function renderPage(route = "/databases") {
  return renderWithProviders(
    <Routes>
      <Route path="/databases" element={<Databases />} />
      <Route path="/databases/:id" element={<Probe />} />
    </Routes>,
    { route },
  );
}

function signIn(admin: boolean) {
  localStorage.setItem(TOKEN_KEY, "fake-token");
  localStorage.setItem(ROLES_KEY, JSON.stringify(admin ? ["ADMIN"] : []));
}

describe("Databases page", () => {
  beforeEach(() => signIn(true));
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("why the last import failed keeps its tab stop here: the row has no written reason to go to, only the page of the database", async () => {
    const failed = database({ lastSync: syncRun({ status: "FAILED", problem: "TIMED_OUT" }) });
    vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/databases", respond: page([failed]) }]));
    renderPage();

    const row = (await screen.findByRole("link", { name: "billing" })).closest("tr")!;
    const badge = within(row).getByText("Failed").closest<HTMLElement>(".mantine-Badge-root")!;
    expect(badge).toHaveAttribute("tabindex", "0");
    expect(badge).toHaveAccessibleDescription("The server did not answer in time.");
  });

  test("lists databases with host, counts and the last import", async () => {
    vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/databases", respond: page([BILLING, LEDGER]) }]));
    renderPage();

    const row = (await screen.findByRole("link", { name: "billing" })).closest("tr")!;
    expect(screen.getByRole("table", { name: "Databases" })).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "billing" })).toHaveAttribute("href", "/databases/1");
    expect(within(row).getByText("PostgreSQL")).toBeInTheDocument();
    expect(within(row).getByText("db.internal:5432")).toBeInTheDocument();
    expect(within(row).getByText("14")).toBeInTheDocument();
    expect(within(row).getByText("Succeeded")).toBeInTheDocument();
    const other = screen.getByRole("link", { name: "ledger" }).closest("tr")!;
    expect(within(other).getByText("Schema document only")).toBeInTheDocument();
    expect(within(other).getByText("Never imported")).toBeInTheDocument();
  });

  test("shows the empty state and a load failure", async () => {
    vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/databases", respond: page([]) }]));
    const { unmount } = renderPage();
    expect(await screen.findByText("No databases yet")).toBeInTheDocument();
    unmount();

    vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/databases", respond: { status: 500, body: {} } }]));
    renderPage();
    expect(await screen.findByText("Failed to load databases")).toBeInTheDocument();
    expect(screen.getByText("Load failed (500)")).toBeInTheDocument();
  });

  test("the engine filter and the sort header go to the request", async () => {
    const fetchMock = mockFetch([{ match: "/api/v1/databases", respond: page([BILLING]) }]);
    vi.stubGlobal("fetch", fetchMock);
    const user = userEvent.setup();
    renderPage();
    await screen.findByText("billing");

    await user.click(screen.getByRole("button", { name: /filters/i }));
    fireEvent.click(screen.getByLabelText("Engine", { selector: "input" }));
    fireEvent.click(await screen.findByRole("option", { name: "ClickHouse" }));
    await waitFor(() =>
      expect(fetchMock.mock.calls.some(([url]) => String(url).includes("engine=CLICKHOUSE"))).toBe(true),
    );

    await user.click(screen.getByRole("button", { name: "Engine" }));
    await waitFor(() =>
      expect(fetchMock.mock.calls.some(([url]) => String(url).includes("sort=engine"))).toBe(true),
    );
  });

  test("the name filter is sent as q", async () => {
    const fetchMock = mockFetch([{ match: "/api/v1/databases", respond: page([BILLING]) }]);
    vi.stubGlobal("fetch", fetchMock);
    const user = userEvent.setup();
    renderPage();
    await screen.findByText("billing");

    await user.click(screen.getByRole("button", { name: /filters/i }));
    await user.type(screen.getByLabelText("Name"), "bill");
    await waitFor(() => expect(fetchMock.mock.calls.some(([url]) => String(url).includes("q=bill"))).toBe(true));
  });

  test("a regular user sees no New button and no row menu", async () => {
    signIn(false);
    vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/databases", respond: page([BILLING]) }]));
    renderPage();
    await screen.findByText("billing");
    expect(screen.queryByRole("button", { name: "New database" })).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /Operations for/ })).not.toBeInTheDocument();
  });

  test("an administrator adds a database from the modal", async () => {
    const toast = vi.spyOn(notifications, "show").mockReturnValue("id");
    let created: unknown = null;
    vi.stubGlobal(
      "fetch",
      mockFetch([
        { match: "/api/v1/databases", respond: page([]) },
        {
          method: "POST",
          match: "/api/v1/databases",
          respond: (_url, init) => {
            created = JSON.parse(String(init?.body));
            return jsonResponse(201, BILLING);
          },
        },
      ]),
    );
    const user = userEvent.setup();
    renderPage();
    await screen.findByText("No databases yet");

    await user.click(screen.getByRole("button", { name: "New database" }));
    const dialog = await screen.findByRole("dialog");
    await user.type(within(dialog).getByLabelText(/^Name/), "billing");
    await user.type(within(dialog).getByLabelText(/^Host/), "db.internal");
    await user.type(within(dialog).getByLabelText(/^Database name/), "billing");
    await user.type(within(dialog).getByLabelText(/^User/), "hypatia_ro");
    await user.type(within(dialog).getByLabelText(/^Password/), "s3cret");
    await user.click(within(dialog).getByRole("button", { name: "Create" }));

    await waitFor(() => expect(created).not.toBeNull());
    expect(created).toEqual({
      name: "billing",
      engine: "POSTGRESQL",
      connection: {
        host: "db.internal",
        port: 5432,
        databaseName: "billing",
        username: "hypatia_ro",
        password: "s3cret",
        tls: "VERIFIED",
        schemas: [],
        schedule: null,
        passwordToUnverifiedServer: false,
      },
    });
    expect(toast).toHaveBeenCalledWith(expect.objectContaining({ message: "Database added", color: "teal" }));
    toast.mockRestore();
  });

  test("a 409 on add says the name is taken and keeps the form", async () => {
    vi.stubGlobal(
      "fetch",
      mockFetch([
        { match: "/api/v1/databases", respond: page([]) },
        { method: "POST", match: "/api/v1/databases", respond: { status: 409, body: { status: 409 } } },
      ]),
    );
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "New database" }));
    const dialog = await screen.findByRole("dialog");
    await user.type(within(dialog).getByLabelText(/^Name/), "billing");
    await user.click(within(dialog).getByRole("switch", { name: /Read the schema over a connection/ }));
    await user.click(within(dialog).getByRole("button", { name: "Create" }));
    expect(await within(dialog).findByText("A database with this name already exists.")).toBeInTheDocument();
  });

  test("a document-only engine has no connection fields", async () => {
    vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/databases", respond: page([LEDGER]) }]));
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Operations for ledger" }));
    await user.click(await screen.findByRole("menuitem", { name: "Edit ledger" }));
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByText(/MongoDB is not read over a connection/)).toBeInTheDocument();
    expect(within(dialog).queryByLabelText(/^Host/)).not.toBeInTheDocument();
  });

  test("import now is offered only with a connection and opens the started run", async () => {
    let started: unknown = null;
    vi.stubGlobal(
      "fetch",
      mockFetch([
        { match: "/api/v1/databases", respond: page([BILLING, LEDGER]) },
        {
          method: "POST",
          match: "/api/v1/databases/1/sync-runs",
          respond: (_url, init) => {
            started = JSON.parse(String(init?.body));
            return jsonResponse(202, syncRun({ id: 42, status: "RUNNING", finishedAt: null }));
          },
        },
      ]),
    );
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Operations for ledger" }));
    expect(screen.queryByRole("menuitem", { name: /Import now: ledger/ })).not.toBeInTheDocument();
    await user.keyboard("{Escape}");

    await user.click(screen.getByRole("button", { name: "Operations for billing" }));
    await user.click(await screen.findByRole("menuitem", { name: "Import now: billing" }));
    expect(await screen.findByTestId("probe")).toHaveTextContent('/databases/1:{"runId":42}');
    expect(started).toEqual({ preview: false });
  });

  test("a refused import shows why", async () => {
    vi.stubGlobal(
      "fetch",
      mockFetch([
        { match: "/api/v1/databases", respond: page([BILLING]) },
        { method: "POST", match: "/api/v1/databases/1/sync-runs", respond: { status: 409, body: { status: 409 } } },
      ]),
    );
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Operations for billing" }));
    await user.click(await screen.findByRole("menuitem", { name: "Import now: billing" }));
    expect(await screen.findByText(/no connection, or an import of it is already running/)).toBeInTheDocument();
  });

  test.each([
    ["connection-password-unreadable", /Hypatia can no longer read the stored password of this connection/],
    ["trusted-certificates-unreadable", /Hypatia can no longer read the certificates stored with this connection/],
  ])("an import refused because what is stored (%s) cannot be read says that, by the type of the refusal", async (type, words) => {
    vi.stubGlobal(
      "fetch",
      mockFetch([
        { match: "/api/v1/databases", respond: page([BILLING]) },
        { method: "POST", match: "/api/v1/databases/1/sync-runs", respond: { status: 409, body: { type: `urn:hypatia:${type}`, status: 409 } } },
      ]),
    );
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Operations for billing" }));
    await user.click(await screen.findByRole("menuitem", { name: "Import now: billing" }));
    expect(await screen.findByText(words)).toBeInTheDocument();
    expect(screen.queryByText(/no connection, or an import of it is already running/)).not.toBeInTheDocument();
  });

  test("deleting says the metadata goes too, then deletes and refetches", async () => {
    let deleted = false;
    vi.stubGlobal(
      "fetch",
      mockFetch([
        { match: "/api/v1/databases", respond: () => jsonResponse(200, page(deleted ? [] : [BILLING]).body) },
        {
          method: "DELETE",
          match: "/api/v1/databases/1",
          respond: () => {
            deleted = true;
            return new Response(null, { status: 204 });
          },
        },
      ]),
    );
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Operations for billing" }));
    await user.click(await screen.findByRole("menuitem", { name: "Delete billing" }));
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByText(/descriptions, classifications and origins entered for them are deleted too/)).toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: "Delete" }));
    await waitFor(() => expect(screen.queryByRole("link", { name: "billing" })).not.toBeInTheDocument());
  });

  test("a delete refused while the database is being imported says so, and can be asked for again", async () => {
    vi.stubGlobal(
      "fetch",
      mockFetch([
        { match: "/api/v1/databases", respond: () => jsonResponse(200, page([BILLING]).body) },
        {
          method: "DELETE",
          match: "/api/v1/databases/1",
          respond: () => jsonResponse(409, { type: "urn:hypatia:database-busy", status: 409, databases: ["billing"] }),
        },
      ]),
    );
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Operations for billing" }));
    await user.click(await screen.findByRole("menuitem", { name: "Delete billing" }));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Delete" }));
    expect(
      await within(dialog).findByText("The database “billing” is being imported or changed, so this request changed nothing. Try again shortly."),
    ).toBeInTheDocument();
    expect(within(dialog).getByRole("button", { name: "Delete" })).toBeEnabled();
  });

  test("the empty overview can open the add form through the route state", async () => {
    vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/databases", respond: page([]) }]));
    renderWithProviders(
      <Routes>
        <Route path="/databases" element={<Databases />} />
      </Routes>,
      { route: { pathname: "/databases", state: { openCreate: true } } as never },
    );
    expect(await screen.findByRole("dialog", { name: "New database" })).toBeInTheDocument();
  });

  test("a page past the end after the list shrank goes to the last page that has rows", async () => {
    let shrunk = false;
    const fetchMock = mockFetch([
      {
        match: "/api/v1/databases",
        respond: (url) => {
          const pageNumber = new URL(url, "http://x").searchParams.get("page");
          if (shrunk) return jsonResponse(200, { items: pageNumber === "1" ? [BILLING] : [], page: Number(pageNumber), pageSize: 20, total: 1 });
          return jsonResponse(200, { items: pageNumber === "1" ? [BILLING] : [LEDGER], page: Number(pageNumber), pageSize: 20, total: 25 });
        },
      },
    ]);
    vi.stubGlobal("fetch", fetchMock);
    const user = userEvent.setup();
    renderPage();
    await screen.findByRole("link", { name: "billing" });
    shrunk = true;
    await user.click(screen.getByRole("button", { name: /^2$/ }));
    const pages = () => fetchMock.mock.calls.map(([url]) => new URL(String(url), "http://x").searchParams.get("page"));
    await waitFor(() => expect(pages().slice(-1)).toEqual(["1"]));
    expect(pages()).toContain("2");
    expect(await screen.findByRole("link", { name: "billing" })).toBeInTheDocument();
    expect(screen.queryByText("No databases yet")).not.toBeInTheDocument();
  });

  test("the name filter takes at most the 200 characters the server accepts and ignores a longer remembered one", async () => {
    localStorage.setItem("hypatia.viewSettings.databases.filter.q", JSON.stringify("x".repeat(250)));
    const fetchMock = mockFetch([{ match: "/api/v1/databases", respond: page([BILLING]) }]);
    vi.stubGlobal("fetch", fetchMock);
    const user = userEvent.setup();
    renderPage();
    await screen.findByRole("link", { name: "billing" });
    expect(fetchMock.mock.calls.every(([url]) => !new URL(String(url), "http://x").searchParams.has("q"))).toBe(true);
    await user.click(screen.getByRole("button", { name: /Filters/ }));
    expect(screen.getByRole("textbox", { name: "Name" })).toHaveAttribute("maxlength", "200");
  });

  test("closing the create dialog returns the focus to the button that opened it", async () => {
    vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/databases", respond: page([BILLING]) }]));
    const user = userEvent.setup();
    renderPage();
    const add = await screen.findByRole("button", { name: "New database" });
    await user.click(add);
    const dialog = await screen.findByRole("dialog", { name: "New database" });
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    await waitFor(() => expect(add).toHaveFocus());
    // Opened again, the form starts fresh.
    await user.click(add);
    expect(within(await screen.findByRole("dialog", { name: "New database" })).getByRole("textbox", { name: /^Name/ })).toHaveValue("");
  });
});
