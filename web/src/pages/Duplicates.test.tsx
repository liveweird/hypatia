import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import Duplicates from "./Duplicates";
import { link, page, ref } from "../test/assetFixtures";
import { database } from "../test/databaseFixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { renderWithProviders } from "../test/render";

const pair = {
  name: "email",
  dataType: "varchar(200)",
  count: 2,
  columns: [ref({ id: 1, path: "billing.public.invoices.email" }), ref({ id: 2, path: "billing.public.customers.email" })],
  linkedIds: [],
};
const trio = {
  name: "created_at",
  dataType: "timestamptz",
  count: 25,
  columns: [1, 2, 3].map((n) => ref({ id: 10 + n, name: "created_at", path: `billing.public.t${n}.created_at` })),
  linkedIds: [12, 13],
};

function setup(items = [pair, trio], extra: MockRoute[] = []) {
  const fetchMock = mockFetch([
    ...extra,
    { match: "/api/v1/duplicate-candidates", respond: () => jsonResponse(200, page(items)) },
    { match: "/api/v1/databases", respond: { status: 200, body: page([database()]) } },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}
const lastParams = (fetchMock: ReturnType<typeof setup>) =>
  new URL(fetchMock.mock.calls.map(([url]) => String(url)).filter((url) => url.startsWith("/api/v1/duplicate-candidates")).at(-1) ?? "", "http://x")
    .searchParams;
const posts = (fetchMock: ReturnType<typeof setup>) =>
  fetchMock.mock.calls.filter(([url, init]) => String(url) === "/api/v1/links" && init?.method === "POST").map(([, init]) => JSON.parse(String(init?.body)));

describe("Duplicates page", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  test("explains how candidates are found and lists the groups", async () => {
    setup();
    renderPage();
    expect(await screen.findByText("billing.public.invoices.email")).toBeInTheDocument();
    expect(screen.getByText(/compares names and types, never data/)).toBeInTheDocument();
    expect(screen.getByText("billing.public.invoices.email")).toBeInTheDocument();
    expect(screen.getByText("varchar(200)")).toBeInTheDocument();
    expect(screen.getByText("25 columns")).toBeInTheDocument();
    expect(screen.getByText("Showing 3 of 25 columns.")).toBeInTheDocument();
  });

  test("columns that are linked already say so, while the group waits for the last one", async () => {
    setup();
    renderPage();
    const group = await screen.findByRole("region", { name: "created_at timestamptz" });
    expect(within(group).getAllByText("Linked")).toHaveLength(2);
    const open = within(group).getByText("billing.public.t1.created_at").parentElement as HTMLElement;
    expect(within(open).queryByText("Linked")).not.toBeInTheDocument();
    expect(within(screen.getByRole("region", { name: "email varchar(200)" })).queryByText("Linked")).not.toBeInTheDocument();
  });

  test("a group of two is marked with one click", async () => {
    const user = userEvent.setup();
    const fetchMock = setup([pair], [{ method: "POST", match: "/api/v1/links", respond: { status: 201, body: link({ kind: "DUPLICATES" }) } }]);
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Mark as duplicates" }));
    await waitFor(() => expect(posts(fetchMock)).toEqual([{ kind: "DUPLICATES", sourceId: 1, targetId: 2 }]));
  });

  test("a larger group needs exactly two chosen columns", async () => {
    const user = userEvent.setup();
    const fetchMock = setup([trio], [{ method: "POST", match: "/api/v1/links", respond: { status: 201, body: link({ kind: "DUPLICATES" }) } }]);
    renderPage();
    const mark = await screen.findByRole("button", { name: "Mark chosen as duplicates" });
    expect(mark).toBeDisabled();
    await user.click(screen.getByRole("checkbox", { name: "Choose billing.public.t1.created_at" }));
    expect(mark).toBeDisabled();
    await user.click(screen.getByRole("checkbox", { name: "Choose billing.public.t3.created_at" }));
    expect(screen.getByRole("checkbox", { name: "Choose billing.public.t2.created_at" })).toBeDisabled();
    await user.click(mark);
    await waitFor(() => expect(posts(fetchMock)).toEqual([{ kind: "DUPLICATES", sourceId: 11, targetId: 13 }]));
  });

  test("a refused link shows the reason and keeps the group", async () => {
    const user = userEvent.setup();
    setup([pair], [{ method: "POST", match: "/api/v1/links", respond: { status: 409, body: { title: "Conflict" } } }]);
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Mark as duplicates" }));
    expect(await screen.findByText(/already linked this way/)).toBeInTheDocument();
    expect(screen.getByText("billing.public.invoices.email")).toBeInTheDocument();
  });

  test("the text and database filters are sent", async () => {
    const user = userEvent.setup();
    const fetchMock = setup();
    renderPage();
    await screen.findByText("billing.public.invoices.email");
    await user.click(screen.getByRole("button", { name: /Filters/ }));
    await user.type(screen.getByRole("textbox", { name: "Name or description" }), "mail");
    await waitFor(() => expect(lastParams(fetchMock).get("q")).toBe("mail"), { timeout: 2000 });
    await user.click(screen.getByRole("combobox", { name: "Database" }));
    await user.click(await screen.findByRole("option", { name: "billing" }));
    await waitFor(() => expect(lastParams(fetchMock).get("databaseId")).toBe("1"));
  });

  test("shows the empty state, and the status of a failed load", async () => {
    setup([]);
    const first = renderPage();
    expect(await screen.findByText("No candidates found.")).toBeInTheDocument();
    first.unmount();
    vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/duplicate-candidates", respond: { status: 503, body: { title: "x" } } }, { match: "/api/v1/databases", respond: { status: 200, body: page([]) } }]));
    renderPage();
    expect(await screen.findByText("Load failed (503)")).toBeInTheDocument();
    expect(within(document.body).queryByText("No candidates found.")).not.toBeInTheDocument();
  });

  test("with a filter set, an empty list says that nothing matches it, not that there are no candidates yet", async () => {
    localStorage.setItem("hypatia.viewSettings.duplicates.filter.q", JSON.stringify("zed"));
    setup([]);
    renderPage();
    expect(await screen.findByText("No candidates match these filters.")).toBeInTheDocument();
    expect(screen.queryByText("No candidates found.")).not.toBeInTheDocument();
  });

  describe("an empty list says what its answer was asked with, not what the filter box holds now", () => {
    const asked = (fetchMock: ReturnType<typeof setup>) =>
      fetchMock.mock.calls
        .map(([url]) => new URL(String(url), "http://x"))
        .filter((url) => url.pathname === "/api/v1/duplicate-candidates")
        .map((url) => url.searchParams.get("q"));
    function serveByText(answer: (q: string | null) => Response | Promise<Response>) {
      const fetchMock = mockFetch([
        { match: "/api/v1/duplicate-candidates", respond: (url) => answer(new URL(url, "http://x").searchParams.get("q")) },
        { match: "/api/v1/databases", respond: { status: 200, body: page([database()]) } },
      ]);
      vi.stubGlobal("fetch", fetchMock);
      return fetchMock;
    }

    test("a filter just cleared: the empty answer of the filter stays 'nothing matches' until the unfiltered one is there", async () => {
      localStorage.setItem("hypatia.viewSettings.duplicates.filter.q", JSON.stringify("zed"));
      localStorage.setItem("hypatia.viewSettings.duplicates.filtersOpen", "true");
      let release!: () => void;
      const unfiltered = new Promise<Response>((resolve) => {
        release = () => resolve(jsonResponse(200, page([])));
      });
      const fetchMock = serveByText((q) => (q === "zed" ? jsonResponse(200, page([])) : unfiltered));
      const user = userEvent.setup();
      renderPage();
      expect(await screen.findByText("No candidates match these filters.")).toBeInTheDocument();

      await user.click(screen.getByRole("button", { name: "Clear text filter" }));
      expect(screen.queryByText("No candidates found.")).not.toBeInTheDocument();
      await waitFor(() => expect(asked(fetchMock)).toContain(null));
      expect(screen.getByText("No candidates match these filters.")).toBeInTheDocument();

      release();
      expect(await screen.findByText("No candidates found.")).toBeInTheDocument();
    });

    test("a filter just typed: the empty answer of no filter stays 'none yet' until the filtered one is there", async () => {
      localStorage.setItem("hypatia.viewSettings.duplicates.filtersOpen", "true");
      let release!: () => void;
      const filtered = new Promise<Response>((resolve) => {
        release = () => resolve(jsonResponse(200, page([])));
      });
      const fetchMock = serveByText((q) => (q === "zed" ? filtered : jsonResponse(200, page([]))));
      const user = userEvent.setup();
      renderPage();
      expect(await screen.findByText("No candidates found.")).toBeInTheDocument();

      await user.type(screen.getByRole("textbox", { name: "Name or description" }), "zed");
      expect(screen.queryByText("No candidates match these filters.")).not.toBeInTheDocument();
      await waitFor(() => expect(asked(fetchMock)).toContain("zed"));
      expect(screen.getByText("No candidates found.")).toBeInTheDocument();

      release();
      expect(await screen.findByText("No candidates match these filters.")).toBeInTheDocument();
    });
  });
});

function renderPage() {
  return renderWithProviders(<Duplicates />, { route: "/duplicates" });
}
