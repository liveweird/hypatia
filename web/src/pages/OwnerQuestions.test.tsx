import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { act, screen, waitFor, within } from "@testing-library/react";
import { QueryClient } from "@tanstack/react-query";
import { useLocation } from "react-router-dom";
import OwnerQuestions from "./OwnerQuestions";
import type { Asset } from "../api/assets";
import { clearSession } from "../api/session";
import { OWNER_QUESTION_CHANGED } from "../api/ownerQuestions";
import { asset, ownerRef, page } from "../test/assetFixtures";
import { database } from "../test/databaseFixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { renderWithProviders } from "../test/render";
import { showSuccessToast } from "../utils/toast";

vi.mock("../utils/toast", () => ({ showSuccessToast: vi.fn() }));

const payments = ownerRef({ id: 3, name: "Payments" });
const platform = ownerRef({ id: 4, key: "platform", name: "Platform" });

function question(id: number, path: string, extra: Partial<Asset> = {}): Asset {
  return asset({
    id,
    name: path.split(".").at(-1),
    path,
    owner: payments,
    toadieOwner: { owner: platform, team: { identifier: "platform-team", title: "Platform team" } },
    ownerQuestion: { state: "OPEN", keptAt: null, keptByName: null },
    ...extra,
  });
}

const invoices = question(10, "billing.public.invoices");
const customers = question(11, "billing.public.customers");
const orders = question(12, "billing.public.orders");

/** The server: the two lists, and the two answers, which change them. `changed` holds the assets whose owners are others by now. */
function server(open: Asset[] = [invoices, customers, orders], kept: Asset[] = []) {
  const state = { open: [...open], kept: [...kept], changed: new Map<number, Response>() };
  const list = (url: string) => {
    const asked = new URL(url, "http://x").searchParams;
    const rows = asked.get("state") === "KEPT" ? state.kept : state.open;
    const size = Number(asked.get("pageSize"));
    const at = Number(asked.get("page"));
    return jsonResponse(200, { items: rows.slice((at - 1) * size, at * size), page: at, pageSize: size, total: rows.length });
  };
  const answer = (url: string) => {
    const [, id, what] = /assets\/(\d+)\/owner-question\/(\w+)/.exec(url)!;
    const refused = state.changed.get(Number(id));
    if (refused) return refused.clone();
    const row = [...state.open, ...state.kept].find((a) => a.id === Number(id))!;
    state.open = state.open.filter((a) => a.id !== row.id);
    state.kept = state.kept.filter((a) => a.id !== row.id);
    if (what === "keep") state.kept.push({ ...row, ownerQuestion: { state: "KEPT", keptAt: 1_700_000_000_000, keptByName: "Alice" } });
    return new Response(null, { status: 204 });
  };
  return { state, list, answer };
}

const gone = () => jsonResponse(404, { title: "Not Found", status: 404 });
const othersNow = () => jsonResponse(409, { type: OWNER_QUESTION_CHANGED, title: "Conflict", status: 409 });

function setup(backend = server(), { read = true, extra = [] as MockRoute[] } = {}) {
  const fetchMock = mockFetch([
    ...extra,
    { match: "/api/v1/owner-questions", respond: backend.list },
    { method: "POST", match: /\/owner-question\//, respond: backend.answer },
    { match: "/api/v1/databases", respond: () => jsonResponse(200, page([database({ id: 1, name: "billing" })])) },
    { match: "/api/v1/toadie", respond: () => jsonResponse(200, { browserUrl: null, reading: { enabled: read } }) },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}

function Location() {
  const location = useLocation();
  return <output data-testid="location">{location.search}</output>;
}

function renderPage(route = "/owner-questions", queryClient?: QueryClient) {
  return renderWithProviders(
    <>
      <OwnerQuestions />
      <Location />
    </>,
    { route, queryClient },
  );
}

type Setup = ReturnType<typeof setup>;
const listCalls = (fetchMock: Setup) =>
  fetchMock.mock.calls.map(([url]) => String(url)).filter((url) => url.startsWith("/api/v1/owner-questions"));
const asked = (fetchMock: Setup) => new URL(listCalls(fetchMock).at(-1) ?? "", "http://x").searchParams;
const sent = (fetchMock: Setup) =>
  fetchMock.mock.calls.filter(([, init]) => init?.method === "POST").map(([url, init]) => [String(url), JSON.parse(String(init!.body))]);

const table = () => screen.findByRole("table", { name: "Owners to decide" });
const rows = () => within(screen.getByRole("table", { name: "Owners to decide" })).getAllByRole("row").slice(1);
const tick = (path: string) => screen.getByRole("checkbox", { name: `Select ${path}` });
const tickAll = () => screen.getByRole("checkbox", { name: "Select all rows on this page" });
const press = (name: string) => userEvent.click(screen.getByRole("button", { name }));
const KEEP = "Keep the owners set by hand";
const FOLLOW = "Follow Toadie";
const pair = { ownerId: 3, toadieOwnerId: 4 };

beforeEach(() => {
  localStorage.setItem("hypatia.auth.token", "fake-token");
  vi.mocked(showSuccessToast).mockClear();
});
afterEach(() => {
  vi.unstubAllGlobals();
  localStorage.clear();
});

describe("Owners to decide", () => {
  test("lists each asset with its kind and path, both owners and the team, and asks for what waits", async () => {
    const fetchMock = setup();
    renderPage();
    await table();
    expect(rows()).toHaveLength(3);
    const first = within(rows()[0]);
    expect(first.getByRole("link", { name: "invoices" })).toHaveAttribute("href", "/assets/10");
    expect(rows()[0]).toHaveTextContent("Table · billing.public.invoices");
    expect(first.getByText("Payments")).toBeInTheDocument();
    expect(first.getByText("Platform")).toBeInTheDocument();
    expect(first.getByText("Team Platform team")).toBeInTheDocument();
    expect(screen.queryByRole("columnheader", { name: "Kept by" })).not.toBeInTheDocument();
    expect(asked(fetchMock).get("state")).toBe("OPEN");
    expect(asked(fetchMock).has("sort")).toBe(false);
    expect(screen.queryByRole("region", { name: "Bulk actions" })).not.toBeInTheDocument();
  });

  test("the kept ones say who kept them and offer only to follow Toadie; the choice is in the address and remembered", async () => {
    const backend = server([], [question(10, "billing.public.invoices", { ownerQuestion: { state: "KEPT", keptAt: 1_700_000_000_000, keptByName: "Alice" } })]);
    const fetchMock = setup(backend);
    const { unmount } = renderPage();
    await screen.findByText("Nothing to decide");
    await userEvent.click(screen.getByRole("radio", { name: "Kept" }));
    await table();
    expect(asked(fetchMock).get("state")).toBe("KEPT");
    expect(screen.getByTestId("location")).toHaveTextContent("state=KEPT");
    expect(screen.getByRole("columnheader", { name: "Kept by" })).toBeInTheDocument();
    expect(rows()[0]).toHaveTextContent("Alice");
    expect(rows()[0].querySelector("time")).not.toBeNull();
    await userEvent.click(tick("billing.public.invoices"));
    expect(screen.queryByRole("button", { name: KEEP })).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: FOLLOW })).toBeInTheDocument();

    unmount();
    renderPage();
    await table();
    expect(screen.getByRole("radio", { name: "Kept" })).toBeChecked();
  });

  test("a database of the address narrows the list, and empty lists say why", async () => {
    const fetchMock = setup(server([]));
    renderPage("/owner-questions?databaseId=1");
    expect(await screen.findByText("Nothing to decide matches these filters")).toBeInTheDocument();
    expect(asked(fetchMock).get("databaseId")).toBe("1");
    await userEvent.click(screen.getByRole("radio", { name: "Kept" }));
    expect(await screen.findByText("No kept owners match these filters")).toBeInTheDocument();
  });

  test("a database that the catalog no longer has is left out, also with the filters closed", async () => {
    const fetchMock = setup();
    renderPage("/owner-questions?databaseId=99");
    expect(await screen.findByText("Part of the link you opened no longer applies, so it was left out.")).toBeInTheDocument();
    await waitFor(() => expect(asked(fetchMock).get("databaseId")).toBeNull());
  });

  test("where Toadie is not read, the page says why it is empty", async () => {
    setup(server([]), { read: false });
    renderPage();
    expect(await screen.findByText("Reading Toadie is switched off, so there is nothing to decide")).toBeInTheDocument();
    expect(screen.getByText("An administrator connects Toadie on the Integration clients page.")).toBeInTheDocument();
  });

  test("a list that cannot be loaded says so and is asked for again", async () => {
    let fail = true;
    const backend = server();
    setup(backend, {
      extra: [{ match: "/api/v1/owner-questions", respond: (url) => (fail ? jsonResponse(500, {}) : backend.list(url)) }],
    });
    renderPage();
    expect(await screen.findByText("The owners to decide could not be loaded")).toBeInTheDocument();
    fail = false;
    await press("Try again");
    await table();
  });

  test("keeps several at once, one request each with the pair shown, without asking first", async () => {
    const fetchMock = setup();
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const invalidated = vi.spyOn(queryClient, "invalidateQueries");
    renderPage("/owner-questions", queryClient);
    await table();
    await userEvent.click(tick("billing.public.invoices"));
    await userEvent.click(tick("billing.public.customers"));
    expect(screen.getByRole("region", { name: "Bulk actions" })).toHaveTextContent("2 selected");
    await press(KEEP);
    await waitFor(() => expect(rows()).toHaveLength(1));
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(sent(fetchMock)).toEqual([
      ["/api/v1/assets/10/owner-question/keep", pair],
      ["/api/v1/assets/11/owner-question/keep", pair],
    ]);
    expect(showSuccessToast).toHaveBeenCalledExactlyOnceWith("2 questions answered");
    // The assets, with their history and this list, which is under them.
    expect(invalidated).toHaveBeenCalledWith({ queryKey: ["assets"] });
    expect(listCalls(fetchMock)).toHaveLength(2);
    expect(screen.queryByRole("region", { name: "Bulk actions" })).not.toBeInTheDocument();
    expect(within(rows()[0]).getByRole("link")).toHaveFocus();
  });

  test("asks before several owners set by hand are taken away, and not before one", async () => {
    const fetchMock = setup();
    renderPage();
    await table();
    await userEvent.click(tickAll());
    await press(FOLLOW);
    const dialog = await screen.findByRole("dialog", { name: "Follow Toadie?" });
    expect(dialog).toHaveTextContent("The owners set by hand on 3 assets are removed, and Toadie decides who owns them.");
    expect(sent(fetchMock)).toEqual([]);
    await userEvent.click(within(dialog).getByRole("button", { name: "Cancel" }));
    expect(sent(fetchMock)).toEqual([]);

    await press(FOLLOW);
    await userEvent.click(within(await screen.findByRole("dialog")).getByRole("button", { name: FOLLOW }));
    expect(await screen.findByText("Nothing to decide")).toBeInTheDocument();
    expect(sent(fetchMock).map(([url]) => url)).toEqual([10, 11, 12].map((id) => `/api/v1/assets/${id}/owner-question/follow`));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
  });

  test("the dialog keeps the number it was opened with while its run goes, whatever the list is read to hold", async () => {
    const backend = server();
    setup(backend, { extra: [{ method: "POST", match: /assets\/10\//, respond: () => new Promise<Response>(() => {}) }] });
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    renderPage("/owner-questions", queryClient);
    await table();
    await userEvent.click(tickAll());
    await press(FOLLOW);
    const dialog = await screen.findByRole("dialog");
    await userEvent.click(within(dialog).getByRole("button", { name: FOLLOW }));
    backend.state.open = [invoices, customers];
    await act(() => queryClient.invalidateQueries({ queryKey: ["assets"] }));
    await waitFor(() => expect(screen.getByRole("region", { name: "Bulk actions", hidden: true })).toHaveTextContent("2 selected"));
    expect(dialog).toHaveTextContent("on 3 assets");
  });

  test("a ticked row for which Toadie names another owner meanwhile is chosen no longer", async () => {
    const backend = server();
    setup(backend);
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    renderPage("/owner-questions", queryClient);
    await table();
    await userEvent.click(tick("billing.public.invoices"));
    const data = ownerRef({ id: 5, key: "data", name: "Data" });
    backend.state.open = [{ ...invoices, toadieOwner: { ...invoices.toadieOwner!, owner: data } }, customers, orders];
    await act(() => queryClient.invalidateQueries({ queryKey: ["assets"] }));
    expect(await screen.findByText("Data")).toBeInTheDocument();
    expect(tick("billing.public.invoices")).not.toBeChecked();
    expect(screen.queryByRole("region", { name: "Bulk actions" })).not.toBeInTheDocument();
  });

  test("another page starts with nothing chosen, and a last page that is answered away gives way to the one before", async () => {
    const many = Array.from({ length: 22 }, (_, i) => question(100 + i, `billing.public.t${100 + i}`));
    const fetchMock = setup(server(many));
    renderPage();
    await table();
    await userEvent.click(tick("billing.public.t100"));
    await press("Next page");
    await waitFor(() => expect(rows()).toHaveLength(2));
    expect(screen.queryByRole("region", { name: "Bulk actions" })).not.toBeInTheDocument();
    await press("Previous page");
    await waitFor(() => expect(rows()).toHaveLength(20));
    expect(tick("billing.public.t100")).not.toBeChecked();

    await press("Next page");
    await waitFor(() => expect(rows()).toHaveLength(2));
    await userEvent.click(tickAll());
    await press(KEEP);
    await waitFor(() => expect(rows()).toHaveLength(20));
    expect(asked(fetchMock).get("page")).toBe("1");
  });

  test("one chosen row is followed at once", async () => {
    const fetchMock = setup();
    renderPage();
    await table();
    await userEvent.click(tick("billing.public.orders"));
    await press(FOLLOW);
    await waitFor(() => expect(rows()).toHaveLength(2));
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(sent(fetchMock)).toEqual([["/api/v1/assets/12/owner-question/follow", pair]]);
    expect(showSuccessToast).toHaveBeenCalledWith("1 question answered");
  });

  test("an asset that has changed or gone is counted and passed over", async () => {
    const backend = server();
    backend.state.changed.set(10, othersNow());
    backend.state.changed.set(11, gone());
    const fetchMock = setup(backend);
    renderPage();
    await table();
    await userEvent.click(tickAll());
    await press(KEEP);
    expect(
      await screen.findByText("2 assets were passed over because they had changed or are gone. Nothing was changed for them."),
    ).toBeInTheDocument();
    expect(sent(fetchMock)).toHaveLength(3);
    expect(showSuccessToast).toHaveBeenCalledExactlyOnceWith("1 question answered");
    expect(screen.queryByText("Not every question was answered")).not.toBeInTheDocument();
    await press("Dismiss this note");
    expect(screen.queryByText(/passed over/)).not.toBeInTheDocument();
  });

  test("any other failure ends the run, says what was done and leaves the rest chosen", async () => {
    const backend = server();
    backend.state.changed.set(11, jsonResponse(409, { type: "urn:hypatia:database-busy", databases: ["billing"] }));
    const fetchMock = setup(backend);
    renderPage();
    await table();
    await userEvent.click(tickAll());
    await press(KEEP);
    expect(await screen.findByText("Not every question was answered")).toBeInTheDocument();
    const alert = screen.getByRole("alert");
    expect(alert).toHaveTextContent("The database “billing” is being imported or changed");
    expect(alert).toHaveTextContent("Answered before that: 1 of 3.");
    expect(sent(fetchMock)).toHaveLength(2);
    await waitFor(() => expect(rows()).toHaveLength(2));
    expect(tick("billing.public.customers")).toBeChecked();
    expect(tick("billing.public.orders")).toBeChecked();

    // The next run takes the place of what the last one said.
    backend.state.changed.clear();
    await press(KEEP);
    expect(await screen.findByText("Nothing to decide")).toBeInTheDocument();
    expect(screen.queryByText("Not every question was answered")).not.toBeInTheDocument();
  });

  test("a request with no answer claims nothing about what was saved", async () => {
    setup(server(), { extra: [{ method: "POST", match: /\/owner-question\//, respond: () => Promise.reject(new TypeError("offline")) }] });
    renderPage();
    await table();
    await userEvent.click(tick("billing.public.invoices"));
    await press(KEEP);
    expect(await screen.findByRole("alert")).toHaveTextContent("No answer came, so it is not known whether the last change was saved.");
    expect(screen.getByRole("alert")).toHaveTextContent("Answered before that: 0 of 1.");
  });

  test("a run goes on when the page is left, and what ended it is said when the page is opened again", async () => {
    let release: (response: Response) => void = () => {};
    const backend = server();
    const fetchMock = setup(backend, {
      extra: [{ method: "POST", match: /assets\/10\//, respond: () => new Promise<Response>((resolve) => (release = resolve)) }],
    });
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const first = renderPage("/owner-questions", queryClient);
    await table();
    await userEvent.click(tickAll());
    await press(KEEP);
    // Clearing the selection would stop nothing.
    expect(screen.getByRole("button", { name: "Clear selection" })).toBeDisabled();
    first.unmount();
    renderPage("/owner-questions", queryClient);
    await table();
    // While it goes nothing is chosen.
    expect(tickAll()).toBeDisabled();
    backend.state.changed.set(11, jsonResponse(500, {}));
    act(() => release(new Response(null, { status: 204 })));
    expect(await screen.findByRole("alert")).toHaveTextContent("Answered before that: 1 of 3.");
    expect(sent(fetchMock)).toHaveLength(2);
  });

  test("a run stops when the person has signed out", async () => {
    let release: (response: Response) => void = () => {};
    const fetchMock = setup(server(), {
      extra: [{ method: "POST", match: /assets\/10\//, respond: () => new Promise<Response>((resolve) => (release = resolve)) }],
    });
    renderPage();
    await table();
    await userEvent.click(tickAll());
    await press(KEEP);
    act(() => clearSession());
    await act(async () => release(new Response(null, { status: 204 })));
    expect(sent(fetchMock)).toHaveLength(1);
    expect(showSuccessToast).not.toHaveBeenCalled();
  });
});
