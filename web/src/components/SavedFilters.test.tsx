import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import type { SavedFilter } from "../api/savedFilters";
import Columns from "../pages/Columns";
import Tables from "../pages/Tables";
import { asset, page } from "../test/assetFixtures";
import { database } from "../test/databaseFixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { act, renderWithRouter, screen, waitFor, within } from "../test/render";
import { filterParams, savedFilter, savedFilterRoutes } from "../test/savedFilterFixtures";

// The saved filters of a page, driven on the page of the tables.

// The name and the author are elements of their own (`bdi`), between which the test's DOM reads a space.
const THEIRS = /^Invoices\s*\(\s*Bob\s*\)$/;

const mine = savedFilter({ id: 1, name: "Billing", params: filterParams("q=bill&sort=path") });
const theirs = savedFilter({
  id: 2,
  name: "Invoices",
  visibility: "PUBLIC",
  createdBy: 8,
  createdByName: "Bob",
  params: filterParams("q=inv&sort=-name"),
});

function serve({ saved = [mine, theirs], extra = [] }: { saved?: SavedFilter[]; extra?: MockRoute[] } = {}) {
  const fetchMock = mockFetch([
    ...extra,
    ...savedFilterRoutes(saved),
    { match: "/api/v1/assets", respond: () => jsonResponse(200, page([asset({ id: 10, name: "invoices" })])) },
    { match: "/api/v1/databases", respond: () => jsonResponse(200, page([database({ id: 1, name: "shop" })])) },
    { match: "/api/v1/classifications", respond: { status: 200, body: { items: [] } } },
    { match: "/api/v1/owners", respond: { status: 200, body: { items: [] } } },
    { match: "/api/v1/suggestions/counts", respond: { status: 200, body: { items: [] } } },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}

const render = (entry = "/tables") =>
  renderWithRouter(
    [
      { path: "/tables", element: <Tables /> },
      { path: "/columns", element: <Columns /> },
    ],
    { entries: [entry] },
  );

type Router = ReturnType<typeof render>["router"];
const at = (router: Router) => router.state.location;
const picker = () => screen.getByRole("combobox", { name: "Saved filters" });
const actions = () => screen.getByRole("button", { name: "Saved filters: actions" });

/** What the person remembers, of every view: opening saved filters writes none of it. */
const remembered = () =>
  Object.fromEntries(
    Object.keys(localStorage)
      .filter((key) => key.startsWith("hypatia.viewSettings."))
      .map((key) => [key, localStorage.getItem(key)]),
  );

const requestsOf = (fetchMock: ReturnType<typeof serve>, method: string) =>
  fetchMock.mock.calls
    .filter(([url, init]) => (init?.method ?? "GET") === method && url.startsWith("/api/v1/saved-filters"))
    .map(([url, init]) => ({ url, body: init?.body ? (JSON.parse(String(init.body)) as Record<string, unknown>) : undefined }));

async function open(user: ReturnType<typeof userEvent.setup>, name: string | RegExp) {
  await waitFor(() => expect(picker()).toBeEnabled());
  await user.click(picker());
  await user.click(await screen.findByRole("option", { name }));
}

async function choose(user: ReturnType<typeof userEvent.setup>, item: string) {
  await user.click(actions());
  await user.click(await screen.findByRole("menuitem", { name: item }));
}

/** Types in the text filter of the drawer, and waits until the page says the saved filters are modified. */
async function typeInText(user: ReturnType<typeof userEvent.setup>, text: string) {
  await user.click(screen.getByRole("button", { name: /^Filters/ }));
  await user.type(screen.getByRole("textbox", { name: "Name or description" }), text);
  expect(await screen.findByText("Modified")).toBeInTheDocument();
}

/** The record as another window left it since the list was read: each read of it answers the next of these, the last one again. */
function reads(...versions: Partial<SavedFilter>[]): MockRoute {
  let next = 0;
  return {
    match: "/api/v1/saved-filters/1",
    respond: () => jsonResponse(200, { ...mine, ...versions[Math.min(next++, versions.length - 1)] }),
  };
}

describe("saved filters", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
    localStorage.setItem("hypatia.auth.userId", "1");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("are listed as mine and those shared by others, and opening one goes to its address and writes nothing remembered", async () => {
    localStorage.setItem("hypatia.viewSettings.tables.filter.q", '"my own"');
    const user = userEvent.setup();
    const fetchMock = serve();
    const { router } = render();
    await waitFor(() => expect(picker()).toBeEnabled());
    expect(requestsOf(fetchMock, "GET")[0].url).toContain("view=TABLES");
    await waitFor(() => expect(at(router).search).toBe("?q=my+own"));
    const before = remembered();

    await user.click(picker());
    expect(await screen.findByRole("option", { name: "Billing" })).toBeInTheDocument();
    expect(screen.getByText("Mine")).toBeInTheDocument();
    expect(screen.getByText("Shared by others")).toBeInTheDocument();
    await user.click(screen.getByRole("option", { name: THEIRS }));

    expect(at(router).pathname).toBe("/tables");
    expect(at(router).search).toBe("?q=inv&sort=-name");
    expect(at(router).state).toEqual({ savedFilter: 2 });
    expect(picker()).toHaveValue("Invoices (Bob)");
    await waitFor(() => expect(fetchMock.mock.calls.some(([url]) => url.startsWith("/api/v1/assets?") && url.includes("q=inv"))).toBe(true));
    await act(async () => {});
    expect(remembered()).toEqual(before);
    expect(screen.queryByText("Modified")).not.toBeInTheDocument();
    // Somebody else's: nothing of it can be changed, and whose it is says so.
    expect(screen.getByText(/Only they can change it/)).toHaveTextContent("Saved by Bob. Only they can change it.");
    await user.click(actions());
    expect(await screen.findByRole("menuitem", { name: "Save as new" })).toBeInTheDocument();
    for (const item of ["Save changes", "Rename or share", "Delete"]) {
      expect(screen.queryByRole("menuitem", { name: item })).not.toBeInTheDocument();
    }
  });

  test("the page of the columns asks for its own", async () => {
    const fetchMock = serve();
    render("/columns");
    await waitFor(() => expect(requestsOf(fetchMock, "GET")[0]?.url).toContain("view=COLUMNS"));
  });

  test("a change after opening says Modified, the open one stays, and its maker saves the change", async () => {
    const user = userEvent.setup();
    const fetchMock = serve();
    const { router } = render();
    await open(user, "Billing");
    await user.click(actions());
    expect(await screen.findByRole("menuitem", { name: "Save changes" })).toHaveAttribute("data-disabled");
    await user.keyboard("{Escape}");

    await typeInText(user, "s");
    // The address follows the filter, and the entry still says which is open.
    await waitFor(() => expect(at(router).search).toBe("?q=bills"));
    expect(at(router).state).toEqual({ savedFilter: 1 });
    await choose(user, "Save changes");

    await waitFor(() => expect(screen.queryByText("Modified")).not.toBeInTheDocument());
    expect(requestsOf(fetchMock, "PUT")).toEqual([
      {
        url: "/api/v1/saved-filters/1",
        body: { name: "Billing", visibility: "PRIVATE", view: "TABLES", params: filterParams("q=bills&sort=path") },
      },
    ]);
    expect(picker()).toHaveValue("Billing");
  });

  test("the one that is open, picked again, comes back as it was saved", async () => {
    const user = userEvent.setup();
    serve();
    const { router } = render();
    await open(user, "Billing");
    await typeInText(user, "s");
    await open(user, "Billing");
    // The live address leaves the default sort out again.
    await waitFor(() => expect(at(router).search).toBe("?q=bill"));
    await waitFor(() => expect(screen.queryByText("Modified")).not.toBeInTheDocument());
  });

  test("back and forward between two that were opened show each as the open one", async () => {
    const user = userEvent.setup();
    serve();
    const { router } = render();
    await open(user, "Billing");
    await open(user, THEIRS);
    await act(() => router.navigate(-1));
    expect(at(router).search).toBe("?q=bill");
    expect(picker()).toHaveValue("Billing");
    await act(() => router.navigate(1));
    expect(picker()).toHaveValue("Invoices (Bob)");
    // A link to the page says nothing of any.
    await act(() => router.navigate("/tables?q=bill&sort=path"));
    expect(picker()).toHaveValue("");
  });

  test("what is on screen is saved as a new one, which is then the open one, and the keyboard goes to the actions", async () => {
    const user = userEvent.setup();
    const fetchMock = serve({ saved: [] });
    const { router } = render("/tables?q=bill");
    await waitFor(() => expect(picker()).toBeEnabled());
    await choose(user, "Save as new");
    const dialog = await screen.findByRole("dialog", { name: "Save as new" });
    await user.type(within(dialog).getByRole("textbox", { name: "Name" }), "  My bills  ");
    expect(within(dialog).getByText("Only you can see and open these filters.")).toBeInTheDocument();
    await user.click(within(dialog).getByText("Everyone"));
    expect(within(dialog).getByText("Everyone can open these filters. Only you can change them.")).toBeInTheDocument();
    expect(within(dialog).queryByText(/is not saved/)).not.toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: "Save" }));

    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(requestsOf(fetchMock, "POST")[0].body).toEqual({
      name: "My bills",
      visibility: "PUBLIC",
      view: "TABLES",
      params: filterParams("q=bill&sort=path"),
    });
    await waitFor(() => expect(picker()).toHaveValue("My bills"));
    expect(at(router).search).toBe("?q=bill");
    await waitFor(() => expect(actions()).toHaveFocus());
  });

  test("renaming keeps what is saved, not what is on screen", async () => {
    const user = userEvent.setup();
    const fetchMock = serve();
    render();
    await open(user, "Billing");
    await typeInText(user, "s");
    await choose(user, "Rename or share");
    const dialog = await screen.findByRole("dialog", { name: "Rename or share" });
    const name = within(dialog).getByRole("textbox", { name: "Name" });
    expect(name).toHaveValue("Billing");
    await user.clear(name);
    await user.type(name, "Bills{Enter}");

    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(requestsOf(fetchMock, "PUT")[0].body).toEqual({ name: "Bills", visibility: "PRIVATE", view: "TABLES", params: mine.params });
    await waitFor(() => expect(picker()).toHaveValue("Bills"));
    expect(screen.getByText("Modified")).toBeInTheDocument();
    await waitFor(() => expect(actions()).toHaveFocus());
  });

  test.each([
    ["made only mine", "PUBLIC", "PRIVATE"],
    ["shared", "PRIVATE", "PUBLIC"],
  ] as const)("saving changes keeps the name and who sees it as they are now: %s in another window", async (_, listed, now) => {
    const user = userEvent.setup();
    const fetchMock = serve({
      saved: [{ ...mine, visibility: listed }],
      extra: [reads({ name: "Renamed there", visibility: now, params: filterParams("q=there") })],
    });
    render();
    await open(user, "Billing");
    await typeInText(user, "s");
    await choose(user, "Save changes");
    await waitFor(() => expect(requestsOf(fetchMock, "PUT")).toHaveLength(1));
    // The parameters are what is on screen; the rest is the record's own.
    expect(requestsOf(fetchMock, "PUT")[0].body).toEqual({
      name: "Renamed there",
      visibility: now,
      view: "TABLES",
      params: filterParams("q=bills&sort=path"),
    });
  });

  test.each([
    ["made only mine", "PUBLIC", "PRIVATE", "Only me"],
    ["shared", "PRIVATE", "PUBLIC", "Everyone"],
  ] as const)("renaming starts from the record as it is now, and keeps what another window saved: %s there", async (_, listed, now, said) => {
    const user = userEvent.setup();
    const fetchMock = serve({
      saved: [{ ...mine, visibility: listed }],
      extra: [reads({ visibility: now, params: filterParams("q=there") }, { visibility: now, params: filterParams("q=later") })],
    });
    render();
    await open(user, "Billing");
    await choose(user, "Rename or share");
    const dialog = await screen.findByRole("dialog", { name: "Rename or share" });
    expect(within(dialog).getByRole("radio", { name: said })).toBeChecked();
    await user.type(within(dialog).getByRole("textbox", { name: "Name" }), " mine{Enter}");
    await waitFor(() => expect(requestsOf(fetchMock, "PUT")).toHaveLength(1));
    expect(requestsOf(fetchMock, "PUT")[0].body).toEqual({ name: "Billing mine", visibility: now, view: "TABLES", params: filterParams("q=later") });
  });

  test.each([
    ["made only mine", "PUBLIC", "PRIVATE"],
    ["shared", "PRIVATE", "PUBLIC"],
  ] as const)("what is left untouched in the rename dialog is not written back: %s while it was open", async (_, before, after) => {
    const user = userEvent.setup();
    const fetchMock = serve({ extra: [reads({ visibility: before }, { visibility: after, name: "Renamed there" })] });
    render();
    await open(user, "Billing");
    await choose(user, "Rename or share");
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Save" }));
    await waitFor(() => expect(requestsOf(fetchMock, "PUT")).toHaveLength(1));
    expect(requestsOf(fetchMock, "PUT")[0].body).toMatchObject({ name: "Renamed there", visibility: after });
  });

  test("what is changed in the rename dialog wins over the record", async () => {
    const user = userEvent.setup();
    const fetchMock = serve({ extra: [reads({ visibility: "PRIVATE" }, { visibility: "PRIVATE", name: "Renamed there" })] });
    render();
    await open(user, "Billing");
    await choose(user, "Rename or share");
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByText("Everyone"));
    const name = within(dialog).getByRole("textbox", { name: "Name" });
    await user.clear(name);
    await user.type(name, "Bills{Enter}");
    await waitFor(() => expect(requestsOf(fetchMock, "PUT")).toHaveLength(1));
    expect(requestsOf(fetchMock, "PUT")[0].body).toMatchObject({ name: "Bills", visibility: "PUBLIC" });
  });

  test.each(["Save changes", "Rename or share"])("%s: one that is gone when it is read is said to be gone, and nothing is written", async (item) => {
    const user = userEvent.setup();
    let gone = false;
    const fetchMock = serve({
      extra: [
        { match: "/api/v1/saved-filters", respond: () => jsonResponse(200, page(gone ? [] : [mine])) },
        {
          match: "/api/v1/saved-filters/1",
          respond: () => {
            gone = true;
            return jsonResponse(404, { status: 404, title: "Not Found" });
          },
        },
      ],
    });
    const { router } = render();
    await open(user, "Billing");
    await typeInText(user, "s");
    await choose(user, item);
    expect(await screen.findByRole("alert")).toHaveTextContent("These saved filters no longer exist.");
    await waitFor(() => expect(at(router).state).toBeNull());
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(requestsOf(fetchMock, "PUT")).toEqual([]);
  });

  /** A save that the server failed: its message is on the page. */
  async function failToSave(user: ReturnType<typeof userEvent.setup>) {
    await open(user, "Billing");
    await typeInText(user, "s");
    await choose(user, "Save changes");
    expect(await screen.findByRole("alert")).toHaveTextContent("The filters could not be saved");
  }
  const failing: MockRoute = { method: "PUT", match: "/api/v1/saved-filters/1", respond: { status: 500, body: { status: 500 } } };

  test("a failure to save stays while the filters change, and goes with another that is open", async () => {
    const user = userEvent.setup();
    serve({ extra: [failing] });
    const { router } = render();
    await failToSave(user);
    await user.type(screen.getByRole("textbox", { name: "Name or description" }), "x");
    await waitFor(() => expect(at(router).search).toBe("?q=billsx"));
    expect(screen.getByRole("alert")).toBeInTheDocument();
    await open(user, THEIRS);
    await waitFor(() => expect(screen.queryByRole("alert")).not.toBeInTheDocument());
  });

  test("a failure to save goes with back and forward", async () => {
    const user = userEvent.setup();
    serve({ extra: [failing] });
    const { router } = render("/tables?q=start");
    await failToSave(user);
    await act(() => router.navigate(-1));
    await waitFor(() => expect(screen.queryByRole("alert")).not.toBeInTheDocument());
    await act(() => router.navigate(1));
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test.each([
    ["saved as a new one", "Save as new"],
    ["renamed", "Rename or share"],
    ["deleted", "Delete"],
  ])("a failure to save is gone once the filters are %s", async (_, item) => {
    const user = userEvent.setup();
    let failed = false;
    serve({
      extra: [
        // Only the first write fails, so that a rename after it goes through.
        {
          method: "PUT",
          match: "/api/v1/saved-filters/1",
          respond: () => {
            const status = failed ? 204 : 500;
            failed = true;
            return status === 204 ? new Response(null, { status }) : jsonResponse(status, { status });
          },
        },
      ],
    });
    render();
    await failToSave(user);
    await choose(user, item);
    const dialog = await screen.findByRole("dialog");
    if (item === "Delete") await user.click(within(dialog).getByRole("button", { name: "Delete" }));
    else await user.type(within(dialog).getByRole("textbox", { name: "Name" }), " two{Enter}");
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    await waitFor(() => expect(screen.queryByRole("alert")).not.toBeInTheDocument());
  });

  test.each([
    ["Save as new", "Save as new"],
    ["Rename or share", "Rename or share"],
  ])("a save that ends after its dialog was left does not close the one opened since (%s), nor change which is open", async (item, title) => {
    const user = userEvent.setup();
    let release: () => void = () => undefined;
    const held = new Promise<void>((resolve) => (release = resolve));
    const fetchMock = serve({
      extra: [
        {
          method: "POST",
          match: "/api/v1/saved-filters",
          respond: async () => {
            await held;
            return jsonResponse(201, savedFilter({ id: 50, name: "Slow" }));
          },
        },
      ],
    });
    const { router } = render();
    await open(user, "Billing");
    await choose(user, "Save as new");
    await user.type(await screen.findByRole("textbox", { name: "Name" }), "Slow{Enter}");
    await user.keyboard("{Escape}");
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    await choose(user, item);
    const dialog = await screen.findByRole("dialog", { name: title });
    await openByHistory(router);
    const listed = () => requestsOf(fetchMock, "GET").filter(({ url }) => url.startsWith("/api/v1/saved-filters?")).length;
    const before = listed();
    release();
    // The late save reads the list again once it is through.
    await waitFor(() => expect(listed()).toBeGreaterThan(before));
    await act(async () => {});
    expect(dialog).toBeInTheDocument();
    // Another was opened meanwhile, which the late answer leaves as the open one.
    expect(at(router).state).toEqual({ savedFilter: 2 });
  });

  /** Another saved filter opened by the history, as back and forward do while a dialog is up. */
  async function openByHistory(router: Router) {
    await act(() => router.navigate({ pathname: "/tables", search: "?q=inv&sort=-name" }, { state: { savedFilter: 2 } }));
  }

  test("an entry that already says which is open, as after a reload, shows it and not as modified", async () => {
    serve();
    const { router } = renderWithRouter([{ path: "/tables", element: <Tables /> }], {
      entries: [{ pathname: "/tables", search: "?q=bill", state: { savedFilter: 1 } }],
    });
    await waitFor(() => expect(picker()).toHaveValue("Billing"));
    await act(async () => {});
    expect(screen.queryByText("Modified")).not.toBeInTheDocument();
    expect(at(router).search).toBe("?q=bill");
    expect(at(router).state).toEqual({ savedFilter: 1 });
  });

  test("the empty list says that there are none, and a search that finds nothing only that", async () => {
    const user = userEvent.setup();
    serve();
    render();
    await waitFor(() => expect(picker()).toBeEnabled());
    await user.click(picker());
    await user.type(picker(), "zzz");
    expect(await screen.findByText("No match")).toBeInTheDocument();
    expect(screen.queryByText("No saved filters yet")).not.toBeInTheDocument();
  });

  test("with none saved the picker says so", async () => {
    const user = userEvent.setup();
    serve({ saved: [] });
    render();
    await waitFor(() => expect(picker()).toBeEnabled());
    await user.click(picker());
    expect(await screen.findByText("No saved filters yet")).toBeInTheDocument();
  });

  test("deleting asks first, leaves the filters on screen and gives the keyboard to the actions", async () => {
    const user = userEvent.setup();
    const fetchMock = serve();
    const { router } = render();
    await open(user, "Billing");
    await choose(user, "Delete");
    const dialog = await screen.findByRole("dialog", { name: "Delete these saved filters?" });
    expect(dialog).toHaveTextContent("“Billing” will be deleted for everyone who can see it. The filters on screen stay.");
    await user.click(within(dialog).getByRole("button", { name: "Delete" }));

    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(requestsOf(fetchMock, "DELETE")).toHaveLength(1);
    await waitFor(() => expect(at(router).state).toBeNull());
    expect(at(router).search).toBe("?q=bill");
    expect(picker()).toHaveValue("");
    await waitFor(() => expect(actions()).toHaveFocus());
  });

  test("closing the open one only forgets which it is", async () => {
    const user = userEvent.setup();
    serve();
    const { router } = render();
    await open(user, "Billing");
    const close = screen.getByRole("button", { name: "Close “Billing” (the filters stay as they are)" });
    expect(close).toHaveAttribute("tabindex", "0");
    await user.click(close);
    await waitFor(() => expect(at(router).state).toBeNull());
    expect(at(router).search).toBe("?q=bill");
    expect(picker()).toHaveValue("");
    expect(actions()).toHaveFocus();
  });

  test.each([
    ["a name that is taken", 409, undefined, "You already have saved filters with this name on this page."],
    ["no room for one more", 409, "urn:hypatia:saved-filter-limit", "You cannot keep more saved filters on this page. Delete one to save another."],
    [
      "filters that are too long, or a name the server refuses",
      400,
      undefined,
      "This cannot be saved: the name holds a character that is not allowed, or the filters are too long or too many. Change the name, or take some filters off.",
    ],
  ])("%s is said in the dialog, which keeps what was typed", async (_, status, type, message) => {
    const user = userEvent.setup();
    serve({
      extra: [{ method: "POST", match: "/api/v1/saved-filters", respond: { status, body: { title: "Refused", status, type, detail: "no" } } }],
    });
    render();
    await waitFor(() => expect(picker()).toBeEnabled());
    await choose(user, "Save as new");
    const dialog = await screen.findByRole("dialog");
    await user.type(within(dialog).getByRole("textbox", { name: "Name" }), "Billing{Enter}");
    expect(await within(dialog).findByRole("alert")).toHaveTextContent(message);
    expect(within(dialog).getByRole("textbox", { name: "Name" })).toHaveValue("Billing");
  });

  test("one that was deleted elsewhere is said to be gone, and is no longer the open one", async () => {
    const user = userEvent.setup();
    let gone = false;
    serve({
      extra: [
        { match: "/api/v1/saved-filters", respond: () => jsonResponse(200, page(gone ? [] : [mine])) },
        {
          method: "PUT",
          match: "/api/v1/saved-filters/1",
          respond: () => {
            gone = true;
            return jsonResponse(404, { status: 404, title: "Not Found" });
          },
        },
      ],
    });
    const { router } = render();
    await open(user, "Billing");
    await typeInText(user, "s");
    await choose(user, "Save changes");
    expect(await screen.findByRole("alert")).toHaveTextContent("These saved filters no longer exist.");
    await waitFor(() => expect(at(router).state).toBeNull());
    expect(picker()).toHaveValue("");
    expect(screen.queryByText("Modified")).not.toBeInTheDocument();
  });

  test.each([
    ["renaming", "Rename or share", "PUT", "Save"],
    ["deleting", "Delete", "DELETE", "Delete"],
  ])("%s one that is gone says so in the dialog, which stays, and it is no longer the open one", async (_, item, method, confirm) => {
    const user = userEvent.setup();
    let gone = false;
    serve({
      extra: [
        { match: "/api/v1/saved-filters", respond: () => jsonResponse(200, page(gone ? [] : [mine])) },
        {
          method,
          match: "/api/v1/saved-filters/1",
          respond: () => {
            gone = true;
            return jsonResponse(404, { status: 404, title: "Not Found" });
          },
        },
      ],
    });
    const { router } = render();
    await open(user, "Billing");
    await choose(user, item);
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: confirm }));
    expect(await within(dialog).findByRole("alert")).toHaveTextContent("These saved filters no longer exist.");
    await waitFor(() => expect(at(router).state).toBeNull());
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    await waitFor(() => expect(actions()).toHaveFocus());
  });

  test("a saved database that is gone is left out with a note about saved filters, and they read as modified", async () => {
    const user = userEvent.setup();
    serve({ saved: [savedFilter({ params: filterParams("databaseId=9&sort=path") })] });
    const { router } = render();
    await open(user, "Billing");
    expect(await screen.findByRole("note")).toHaveTextContent(
      "Part of the saved filters you opened no longer applies, so it was left out.",
    );
    expect(await screen.findByText("Modified")).toBeInTheDocument();
    // Nothing of it is left: no filter, and nothing remembered for the address to say so against.
    expect(at(router).search).toBe("");
    expect(at(router).state).toEqual({ savedFilter: 1 });
    // Saved again they are clean, and what was left out is no longer news.
    await choose(user, "Save changes");
    await waitFor(() => expect(screen.queryByText("Modified")).not.toBeInTheDocument());
    expect(screen.queryByRole("note")).not.toBeInTheDocument();
  });

  test("a list that cannot be read is said, and the filters work without it", async () => {
    serve({ extra: [{ match: "/api/v1/saved-filters", respond: { status: 500, body: { status: 500 } } }] });
    render();
    expect(await screen.findByRole("alert")).toHaveTextContent("Saved filters could not be loaded");
    expect(await screen.findByText("invoices")).toBeInTheDocument();
  });
});
