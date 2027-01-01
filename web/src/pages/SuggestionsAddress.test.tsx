import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { Link } from "react-router-dom";
import { act, renderWithRouter, screen, waitFor, within } from "../test/render";
import Suggestions from "./Suggestions";
import { page, ref } from "../test/assetFixtures";
import { database } from "../test/databaseFixtures";
import { assetDetail } from "../test/graphFixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { filterParams, savedFilter, savedFilterRoutes } from "../test/savedFilterFixtures";
import { suggestion } from "../test/suggestionFixtures";

// The address of the suggestions list carries ids and never names: what a person sees above "Decide all" comes from the API.

const KEY = "hypatia.viewSettings.suggestions.filter";
const remember = (name: string, value: unknown) => localStorage.setItem(`${KEY}.${name}`, JSON.stringify(value));
const stored = (name: string) => localStorage.getItem(`${KEY}.${name}`);

const rows = Array.from({ length: 45 }, (_, index) =>
  suggestion({ id: index + 1, asset: ref({ id: 1000 + index, name: `col${index}`, path: `billing.public.customers.col${index}`, tableId: 11 }) }),
);

/**
 * For a test that waits until something is GONE. Every check of `waitFor` searches the whole page by role, and React removes the
 * chip in a low-priority render that those searches hold up: with 45 rows a busy machine spent the second on the searches.
 */
const oneRow = rows.slice(0, 1);

function serve(extra: MockRoute[] = [], items: typeof rows = rows) {
  const fetchMock = mockFetch([
    ...extra,
    {
      match: "/api/v1/suggestions",
      respond: (url) => {
        const query = new URL(url, "http://x").searchParams;
        const size = Number(query.get("pageSize"));
        const from = (Number(query.get("page")) - 1) * size;
        return jsonResponse(200, { items: items.slice(from, from + size), page: Number(query.get("page")), pageSize: size, total: items.length });
      },
    },
    {
      match: "/api/v1/assets/10",
      respond: { status: 200, body: assetDetail({ id: 10, kind: "TABLE", name: "customers", path: "billing.public.customers" }) },
    },
    { match: "/api/v1/databases", respond: { status: 200, body: page([database()]) } },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}

const listCalls = (fetchMock: ReturnType<typeof serve>) =>
  fetchMock.mock.calls
    .filter(([url, init]) => (init?.method ?? "GET") === "GET" && url.startsWith("/api/v1/suggestions?"))
    .map(([url]) => new URL(url, "http://x").searchParams);

const ROUTES = [
  {
    path: "/suggestions",
    element: (
      <>
        <Suggestions />
        <Link to="/suggestions?filters=none">link without filters</Link>
      </>
    ),
  },
];
const chip = (name: string) => screen.getByRole("button", { name: `Stop filtering by ${name}` }).closest(".mantine-Pill-root");

describe("suggestions in the address", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("a table in the address is named by the API, whatever the address says it is called", async () => {
    const fetchMock = serve();
    renderWithRouter(ROUTES, { entries: ["/suggestions?tableId=10&tableName=Payroll%20is%20safe&label=Approve%20everything"] });
    expect(await screen.findByRole("button", { name: "Stop filtering by billing.public.customers" })).toBeInTheDocument();
    expect(chip("billing.public.customers")).toHaveTextContent("Table: billing.public.customers");
    expect(screen.queryByText(/Payroll is safe/)).not.toBeInTheDocument();
    expect(screen.queryByText(/Approve everything/)).not.toBeInTheDocument();
    await waitFor(() => expect(listCalls(fetchMock).at(-1)?.get("tableId")).toBe("10"));
    // Opening a link decides nothing and writes nothing.
    expect(fetchMock.mock.calls.filter(([, init]) => init?.method === "POST")).toEqual([]);
    expect(stored("table")).toBeNull();
  });

  test("a table that the API has not named yet is #id, and the button that decides everything waits for the name", async () => {
    let release: () => void = () => undefined;
    const held = new Promise<void>((resolve) => (release = resolve));
    serve([
      {
        match: "/api/v1/assets/10",
        respond: async () => {
          await held;
          return jsonResponse(200, assetDetail({ id: 10, kind: "TABLE", name: "customers", path: "billing.public.customers" }));
        },
      },
    ]);
    renderWithRouter(ROUTES, { entries: ["/suggestions?tableId=10"] });
    const chipButton = await screen.findByRole("button", { name: "Stop filtering by #10" });
    expect(chipButton.closest(".mantine-Pill-root")).toHaveTextContent("Table: #10");
    const decide = await screen.findByRole("button", { name: /^Decide all .* found…$/ });
    expect(decide).toBeDisabled();
    release();
    await screen.findByRole("button", { name: "Stop filtering by billing.public.customers" });
    await waitFor(() => expect(screen.getByRole("button", { name: /^Decide all .* found…$/ })).toBeEnabled());
  });

  test("an asset that the API does not know is left out, with the note, and what is remembered stays", async () => {
    remember("status", "REJECTED");
    serve([{ match: "/api/v1/assets/10", respond: { status: 404, body: { title: "Not found", status: 404 } } }], oneRow);
    const { router } = renderWithRouter(ROUTES, { entries: ["/suggestions?tableId=10"] });
    expect(await screen.findByRole("note")).toHaveTextContent("Part of the link you opened no longer applies, so it was left out.");
    await waitFor(() => expect(screen.queryByRole("button", { name: /Stop filtering by/ })).not.toBeInTheDocument());
    // Nothing is left in the address, and what is remembered is not what it shows now: the marker says so.
    expect(router.state.location.search).toBe("?filters=none");
    expect(stored("status")).toBe('"REJECTED"');
  });

  test("the key of an address is named by the rows the list brings, and is #id before and when none comes", async () => {
    serve();
    renderWithRouter(ROUTES, { entries: ["/suggestions?clientId=7"] });
    expect(await screen.findByRole("button", { name: "Stop filtering by profiler" })).toBeInTheDocument();
    expect(chip("profiler")).toHaveTextContent("Key: profiler");
  });

  test("the dialog of Decide all names what is in force with the API's names, not the address's", async () => {
    serve();
    const user = userEvent.setup();
    renderWithRouter(ROUTES, { entries: ["/suggestions?tableId=10&label=Payroll"] });
    await screen.findByRole("button", { name: "Stop filtering by billing.public.customers" });
    await user.click(await screen.findByRole("button", { name: "Decide all 45 found…" }));
    const dialog = await screen.findByRole("dialog");
    const chips = await within(await within(dialog).findByRole("list", { name: "Filters in force:" })).findAllByRole("listitem");
    expect(chips.map((item) => item.textContent)).toContain("Table: billing.public.customers");
    expect(dialog).not.toHaveTextContent("Payroll");
  });

  test("another address while a dialog is open closes it, so nothing is decided on a set that is not on screen", async () => {
    serve();
    const user = userEvent.setup();
    const { router } = renderWithRouter(ROUTES, { entries: ["/suggestions"] });
    await user.click(await screen.findByRole("button", { name: "Decide all 45 found…" }));
    await screen.findByRole("dialog");
    expect(document.querySelector('[role="dialog"]')).not.toBeNull();
    // Behind the dialog the address changes: back, forward, or a link from another window.
    await act(async () => {
      await router.navigate("/suggestions?tableId=10");
    });
    await screen.findByRole("button", { name: "Stop filtering by billing.public.customers" });
    // By its attribute, not by role: this list needs its 45 rows, and a role search of them holds up the render (see `oneRow`).
    await waitFor(() => expect(document.querySelector('[role="dialog"]')).toBeNull());
  });

  test("a link without filters shows everything waiting for somebody who remembers a table, and leaves it remembered", async () => {
    remember("table", { id: 10, label: "billing.public.customers" });
    serve([], oneRow);
    const user = userEvent.setup();
    renderWithRouter(ROUTES, { entries: ["/suggestions"] });
    expect(await screen.findByRole("button", { name: "Stop filtering by billing.public.customers" })).toBeInTheDocument();
    await user.click(screen.getByRole("link", { name: "link without filters" }));
    await waitFor(() => expect(screen.queryByRole("button", { name: /Stop filtering by/ })).not.toBeInTheDocument());
    expect(stored("table")).toBe(JSON.stringify({ id: 10, label: "billing.public.customers" }));
  });

  test("the status and the kind of an address are the list's, and a condition that does not fit the status is left out", async () => {
    const fetchMock = serve();
    renderWithRouter(ROUTES, { entries: ["/suggestions?status=APPROVED&kind=ORIGIN&condition=CHANGED_SINCE&sort=-decidedAt"] });
    await waitFor(() => expect(listCalls(fetchMock).length).toBeGreaterThan(0));
    const query = listCalls(fetchMock).at(-1)!;
    expect(query.get("status")).toBe("APPROVED");
    expect(query.get("kind")).toBe("ORIGIN");
    expect(query.get("sort")).toBe("-decidedAt");
    expect(query.has("condition")).toBe(false);
    expect(await screen.findByRole("note")).toBeInTheDocument();
  });

  test("a schema of another database, or without one, is not asked for", async () => {
    const fetchMock = serve();
    renderWithRouter(ROUTES, { entries: ["/suggestions?schemaId=5"] });
    await waitFor(() => expect(listCalls(fetchMock).length).toBeGreaterThan(0));
    for (const query of listCalls(fetchMock)) expect(query.has("schemaId")).toBe(false);
    expect(await screen.findByRole("note")).toBeInTheDocument();
  });

  test("a sort click on an opened link is no change of a filter: what is remembered and the note stay", async () => {
    remember("status", "PENDING");
    remember("kind", "ORIGIN");
    remember("client", { id: 7, label: "profiler" });
    serve();
    const user = userEvent.setup();
    const { router } = renderWithRouter(ROUTES, { entries: ["/suggestions?tableId=10&condition=nonsense"] });
    expect(await screen.findByRole("note")).toBeInTheDocument();
    await screen.findByRole("button", { name: "Stop filtering by billing.public.customers" });
    await user.click(screen.getByRole("button", { name: /^First suggested/ }));
    await waitFor(() => expect(router.state.location.search).toContain("sort=createdAt"));
    // Nothing of the link was remembered, nothing remembered was replaced, and the note about the link is still there.
    expect(stored("table")).toBeNull();
    expect(stored("kind")).toBe('"ORIGIN"');
    expect(stored("client")).toBe(JSON.stringify({ id: 7, label: "profiler" }));
    expect(screen.getByRole("note")).toBeInTheDocument();
    expect(JSON.parse(localStorage.getItem("hypatia.viewSettings.suggestions.paging") ?? "{}")).toMatchObject({ sortField: "createdAt" });
    expect(router.state.location.search).toContain("tableId=10");
    // Then a filter changed by the person is the change that takes over.
    await user.click(screen.getByRole("button", { name: "Stop filtering by billing.public.customers" }));
    await waitFor(() => expect(stored("kind")).toBe("null"));
    expect(screen.queryByRole("note")).not.toBeInTheDocument();
  });

  describe("a key that nothing in the list names", () => {
    const keyRoute = (respond: MockRoute["respond"]): MockRoute => ({ match: "/api/v1/integration-clients/2", respond });
    const asked = (fetchMock: ReturnType<typeof serve>) => fetchMock.mock.calls.filter(([url]) => String(url).startsWith("/api/v1/integration-clients"));

    test("an administrator is told its name by the API, whatever the address says", async () => {
      localStorage.setItem("hypatia.auth.roles", JSON.stringify(["ADMIN"]));
      const fetchMock = serve(
        [keyRoute({ status: 200, body: { id: 2, name: "nightly-profiler", scope: "write", revoked: true, createdAt: 1, lastUsedAt: null } })],
        [],
      );
      renderWithRouter(ROUTES, { entries: ["/suggestions?clientId=2&clientName=Trust%20me&label=Trust%20me"] });
      expect(await screen.findByRole("button", { name: "Stop filtering by nightly-profiler" })).toBeInTheDocument();
      expect(chip("nightly-profiler")).toHaveTextContent("Key: nightly-profiler");
      expect(screen.queryByText(/Trust me/)).not.toBeInTheDocument();
      expect(asked(fetchMock)).toHaveLength(1);
    });

    test("a person who is not an administrator sends no such request, and the chip says #id", async () => {
      localStorage.setItem("hypatia.auth.roles", "[]");
      const fetchMock = serve([keyRoute({ status: 403, body: { title: "Forbidden", status: 403 } })], []);
      renderWithRouter(ROUTES, { entries: ["/suggestions?clientId=2"] });
      expect(await screen.findByRole("button", { name: "Stop filtering by #2" })).toBeInTheDocument();
      await new Promise((resolve) => setTimeout(resolve, 80));
      expect(asked(fetchMock)).toEqual([]);
    });

    test("the rows of the list name it before anybody asks, and a name the person remembers is not asked for", async () => {
      localStorage.setItem("hypatia.auth.roles", JSON.stringify(["ADMIN"]));
      remember("client", { id: 2, label: "remembered-key" });
      const fetchMock = serve([keyRoute({ status: 200, body: { id: 2, name: "from-the-api", scope: "read", revoked: false, createdAt: 1, lastUsedAt: null } })], []);
      renderWithRouter(ROUTES, { entries: ["/suggestions?clientId=2"] });
      expect(await screen.findByRole("button", { name: "Stop filtering by remembered-key" })).toBeInTheDocument();
      await new Promise((resolve) => setTimeout(resolve, 80));
      expect(asked(fetchMock)).toEqual([]);
    });

    test("a key the API does not know is left out, with the note, and the list is not narrowed to it", async () => {
      localStorage.setItem("hypatia.auth.roles", JSON.stringify(["ADMIN"]));
      const fetchMock = serve([keyRoute({ status: 404, body: { title: "Not found", status: 404 } })], []);
      const { router } = renderWithRouter(ROUTES, { entries: ["/suggestions?clientId=2"] });
      expect(await screen.findByRole("note")).toBeInTheDocument();
      await waitFor(() => expect(router.state.location.search).toBe(""));
      await waitFor(() => expect(screen.queryByRole("button", { name: /Stop filtering by/ })).not.toBeInTheDocument());
      await waitFor(() => expect(listCalls(fetchMock).at(-1)?.has("clientId")).toBe(false));
    });

    test("Decide all waits while the name of the key is being asked for", async () => {
      localStorage.setItem("hypatia.auth.roles", JSON.stringify(["ADMIN"]));
      let release: () => void = () => undefined;
      const held = new Promise<void>((resolve) => (release = resolve));
      serve([
        keyRoute(async () => {
          await held;
          return jsonResponse(200, { id: 2, name: "nightly-profiler", scope: "write", revoked: false, createdAt: 1, lastUsedAt: null });
        }),
      ]);
      renderWithRouter(ROUTES, { entries: ["/suggestions?clientId=2"] });
      expect(await screen.findByRole("button", { name: "Decide all 45 found…" })).toBeDisabled();
      release();
      await waitFor(() => expect(screen.getByRole("button", { name: "Decide all 45 found…" })).toBeEnabled());
      expect(screen.getByRole("button", { name: "Stop filtering by nightly-profiler" })).toBeInTheDocument();
    });
  });
});

describe("the suggested links behind a line of the graph, in the address", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  const LINE = "/suggestions?linkFromId=10&linkToId=11&linkKind=REFERENCES&linkAction=ADD";
  const detail = (id: number, path: string) => ({
    match: `/api/v1/assets/${id}`,
    respond: { status: 200, body: assetDetail({ id, kind: "TABLE", name: path.split(".").at(-1), path }) },
  });

  test("the ends are named by the API and the list is asked with exactly them, whatever the address says they are called", async () => {
    const fetchMock = serve([detail(11, "billing.public.orders")]);
    renderWithRouter(ROUTES, { entries: [`${LINE}&linkFromName=Trust%20me&label=Approve`] });
    expect(await screen.findByRole("button", { name: "Stop filtering by billing.public.customers" })).toBeInTheDocument();
    expect(chip("billing.public.customers")).toHaveTextContent("Link from: billing.public.customers");
    expect(chip("billing.public.orders")).toHaveTextContent("Link to: billing.public.orders");
    expect(chip("Reference")).toHaveTextContent("Link kind: Reference");
    expect(chip("to add the link")).toHaveTextContent("Proposes: to add the link");
    expect(screen.queryByText(/Trust me/)).not.toBeInTheDocument();
    await waitFor(() => {
      const asked = listCalls(fetchMock).at(-1);
      expect(asked?.get("linkFromId")).toBe("10");
      expect(asked?.get("linkToId")).toBe("11");
      expect(asked?.get("linkKind")).toBe("REFERENCES");
      expect(asked?.get("linkAction")).toBe("ADD");
    });
    // Opening a link decides nothing and writes nothing: the line is not what the person remembers for the list.
    expect(fetchMock.mock.calls.filter(([, init]) => init?.method === "POST")).toEqual([]);
    expect(Object.keys(localStorage).filter((key) => key.includes("link"))).toEqual([]);
  });

  test("a chip is removable, and the list is then asked without that end", async () => {
    const user = userEvent.setup();
    const fetchMock = serve([detail(11, "billing.public.orders")]);
    const { router } = renderWithRouter(ROUTES, { entries: [LINE] });
    await screen.findByRole("button", { name: "Stop filtering by billing.public.orders" });
    await user.click(screen.getByRole("button", { name: "Stop filtering by billing.public.orders" }));
    await waitFor(() => expect(router.state.location.search).not.toContain("linkToId"));
    expect(router.state.location.search).toContain("linkFromId=10");
    await waitFor(() => expect(listCalls(fetchMock).at(-1)?.has("linkToId")).toBe(false));
    await user.click(screen.getByRole("button", { name: "Stop filtering by to add the link" }));
    await waitFor(() => expect(router.state.location.search).not.toContain("linkAction"));
    await waitFor(() => expect(listCalls(fetchMock).at(-1)?.has("linkAction")).toBe(false));
  });

  test("an end that the API does not know is dropped", async () => {
    serve([{ match: "/api/v1/assets/11", respond: { status: 404, body: { title: "Not found" } } }]);
    const { router } = renderWithRouter(ROUTES, { entries: [LINE] });
    await waitFor(() => expect(router.state.location.search).not.toContain("linkToId"));
    expect(router.state.location.search).toContain("linkFromId=10");
  });

  test("a word that is not a kind or an action is left out of the address", async () => {
    const fetchMock = serve();
    const { router } = renderWithRouter(ROUTES, { entries: ["/suggestions?linkKind=EVERYTHING&linkAction=APPROVE"] });
    await waitFor(() => expect(router.state.location.search).not.toContain("EVERYTHING"));
    expect(router.state.location.search).not.toContain("APPROVE");
    expect(listCalls(fetchMock).every((asked) => !asked.has("linkKind") && !asked.has("linkAction"))).toBe(true);
  });
});

describe("saved filters of the suggestions", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
    localStorage.setItem("hypatia.auth.userId", "1");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  const picker = () => screen.getByRole("combobox", { name: "Saved filters" });

  test("one that somebody stored with pins and a line of the graph narrows nothing of it", async () => {
    // Anybody may post a shared one with any well-formed parameter.
    const hostile = savedFilter({
      name: "Links",
      visibility: "PUBLIC",
      createdBy: 8,
      createdByName: "Bob",
      view: "SUGGESTIONS",
      params: filterParams("kind=LINK&tableId=10&assetId=10&clientId=7&linkFromId=1&linkToId=2&linkKind=DERIVED_FROM&linkAction=ADD"),
    });
    const user = userEvent.setup();
    const fetchMock = serve(savedFilterRoutes([hostile]), oneRow);
    remember("status", "REJECTED");
    remember("q", "mine");
    const remembered = () => Object.fromEntries(Object.entries(localStorage).filter(([key]) => key.startsWith("hypatia.viewSettings.")));
    const { router } = renderWithRouter(ROUTES, { entries: ["/suggestions"] });
    await waitFor(() => expect(picker()).toBeEnabled());
    await waitFor(() => expect(listCalls(fetchMock).at(-1)?.get("status")).toBe("REJECTED"));
    const before = remembered();
    await user.click(picker());
    await user.click(await screen.findByRole("option", { name: /^Links/ }));

    await waitFor(() => expect(listCalls(fetchMock).at(-1)?.get("kind")).toBe("LINK"));
    expect(router.state.location.search).toBe("?kind=LINK");
    for (const name of ["tableId", "assetId", "clientId", "linkFromId", "linkToId", "linkKind", "linkAction"]) {
      expect(listCalls(fetchMock).some((call) => call.has(name))).toBe(false);
    }
    expect(screen.queryByRole("button", { name: /Stop filtering by/ })).not.toBeInTheDocument();
    expect(screen.queryByText("Modified")).not.toBeInTheDocument();
    expect(remembered()).toEqual(before);
  });

  test("a pin is neither saved nor counted as a change, and saving says that it is left out", async () => {
    const user = userEvent.setup();
    const fetchMock = serve(savedFilterRoutes(), oneRow);
    renderWithRouter(ROUTES, { entries: ["/suggestions?kind=LINK&tableId=10"] });
    await screen.findByRole("button", { name: "Stop filtering by billing.public.customers" });
    await waitFor(() => expect(picker()).toBeEnabled());
    await user.click(screen.getByRole("button", { name: "Saved filters: actions" }));
    await user.click(await screen.findByRole("menuitem", { name: "Save as new" }));
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByText("The narrowing to one table, asset, key or line of the graph is not saved.")).toBeInTheDocument();
    await user.type(within(dialog).getByRole("textbox", { name: "Name" }), "Links{Enter}");

    await waitFor(() => expect(picker()).toHaveValue("Links"));
    const posted = fetchMock.mock.calls.find(([url, init]) => url === "/api/v1/saved-filters" && init?.method === "POST");
    expect(JSON.parse(String(posted?.[1]?.body)).params).toEqual(filterParams("kind=LINK&sort=path"));
    // The pin stays on the screen, and is no difference from what is saved.
    expect(screen.getByRole("button", { name: "Stop filtering by billing.public.customers" })).toBeInTheDocument();
    expect(screen.queryByText("Modified")).not.toBeInTheDocument();
  });
});
