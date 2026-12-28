import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { act, fireEvent, screen, waitFor, within } from "@testing-library/react";
import { QueryClient } from "@tanstack/react-query";
import { useLocation } from "react-router-dom";
import ResultsToCheck from "./ResultsToCheck";
import type { LineageCheck } from "../api/lineageChecks";
import { clearSession } from "../api/session";
import { page, ref } from "../test/assetFixtures";
import { classificationRef, database } from "../test/databaseFixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { renderWithProviders, renderWithRouter } from "../test/render";
import { showSuccessToast } from "../utils/toast";

vi.mock("../utils/toast", () => ({ showSuccessToast: vi.fn() }));

const gdpr = classificationRef();
const column = (id: number, path: string) => ref({ id, name: path.split(".").at(-1)!, path, tableId: Math.floor(id / 10) });
const check = (fromId: number, from: string, toId: number, to: string, extra: Partial<LineageCheck> = {}): LineageCheck => ({
  classification: gdpr,
  from: column(fromId, from),
  to: column(toId, to),
  exemptionId: null,
  note: null,
  exemptedAt: null,
  exemptedByName: null,
  silentBecause: null,
  ...extra,
});

const FROM_A = "shop.public.orders.email";
const FROM_B = "shop.public.users.email";
const FROM_C = "shop.public.orders.phone";
const TO_A = "shop.public.totals.contact";
const TO_C = "shop.public.totals.phone";
/** Three pairs: two of them of one result. */
const first = check(11, FROM_A, 31, TO_A);
const second = check(21, FROM_B, 31, TO_A);
const third = check(12, FROM_C, 32, TO_C);
const TO_D = "shop.public.totals.fax";
const fourth = check(13, "shop.public.orders.fax", 33, TO_D);
const decided = check(12, FROM_C, 32, TO_C, {
  exemptionId: 7,
  note: "Only **yes** or no.",
  exemptedAt: 1_700_000_000_000,
  exemptedByName: "Alice",
});
/** A decision that says nothing now. */
const silent = check(12, FROM_C, 32, TO_C, { ...decided, silentBecause: "RESULT_MARKED" });

/** The server: what it lists, and the three decisions, which change that. */
function server(toCheck: LineageCheck[] = [first, third], exempt: LineageCheck[] = [], silentOnes: LineageCheck[] = []) {
  const state = { toCheck: [...toCheck], exempt: [...exempt], silent: [...silentOnes] };
  const list = (url: string) => {
    const asked = new URL(url, "http://x").searchParams;
    const lists: Record<string, LineageCheck[]> = { TO_CHECK: state.toCheck, EXEMPT: state.exempt, SILENT: state.silent };
    const rows = lists[asked.get("state")!];
    const size = Number(asked.get("pageSize"));
    const at = Number(asked.get("page"));
    return jsonResponse(200, { items: rows.slice((at - 1) * size, at * size), page: at, pageSize: size, total: rows.length });
  };
  const mark = (_url: string, init?: RequestInit) => {
    const { assetIds, addClassificationIds } = JSON.parse(String(init?.body)) as { assetIds: number[]; addClassificationIds: number[] };
    state.toCheck = state.toCheck.filter((row) => !(assetIds.includes(row.to.id) && addClassificationIds.includes(row.classification.id)));
    return jsonResponse(200, { changed: assetIds.length, unchanged: 0 });
  };
  const exemptIt = (_url: string, init?: RequestInit) => {
    const { fromId, toId } = JSON.parse(String(init?.body)) as { fromId: number; toId: number };
    const found = state.toCheck.find((row) => row.from.id === fromId && row.to.id === toId)!;
    state.toCheck = state.toCheck.filter((row) => row !== found);
    state.exempt.push({ ...found, exemptionId: 7, exemptedAt: 1_700_000_000_000, exemptedByName: "Bob" });
    return jsonResponse(201, {});
  };
  const takeBack = () => {
    state.toCheck.push(...state.exempt.map((row) => ({ ...row, exemptionId: null, note: null, exemptedAt: null, exemptedByName: null })));
    state.exempt = [];
    state.silent = [];
    return new Response(null, { status: 204 });
  };
  return { state, list, mark, exemptIt, takeBack };
}

type Server = ReturnType<typeof server>;

function setup(backend: Server = server(), extra: MockRoute[] = []) {
  const fetchMock = mockFetch([
    ...extra,
    { match: "/api/v1/lineage/checks", respond: backend.list },
    { method: "POST", match: "/api/v1/assets/metadata", respond: backend.mark },
    { method: "POST", match: "/api/v1/lineage/exemptions", respond: backend.exemptIt },
    { method: "DELETE", match: "/api/v1/lineage/exemptions/7", respond: backend.takeBack },
    { match: "/api/v1/classifications", respond: () => jsonResponse(200, { items: [gdpr, classificationRef({ id: 2, key: "pci", name: "PCI" })] }) },
    { match: "/api/v1/databases", respond: () => jsonResponse(200, page([database({ id: 1, name: "shop" })])) },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}

function Location() {
  const location = useLocation();
  return <output data-testid="location">{location.search}</output>;
}

function renderPage(route = "/results-to-check", { portals = false, queryClient }: { portals?: boolean; queryClient?: QueryClient } = {}) {
  return renderWithProviders(
    <>
      <ResultsToCheck />
      <Location />
    </>,
    { route, portals, queryClient },
  );
}

type Setup = ReturnType<typeof setup>;
const listCalls = (fetchMock: Setup) => fetchMock.mock.calls.map(([url]) => String(url)).filter((url) => url.startsWith("/api/v1/lineage/checks"));
const asked = (fetchMock: Setup) => new URL(listCalls(fetchMock).at(-1) ?? "", "http://x").searchParams;
const sent = (fetchMock: Setup, method: string) =>
  fetchMock.mock.calls.filter(([, init]) => init?.method === method).map(([url, init]) => [String(url), init?.body ? JSON.parse(String(init.body)) : null]);

const table = () => screen.findByRole("table", { name: "Results to check" });
const list = () => screen.getByRole("group", { name: "Results to check" });
/** The body rows, in their order. */
const rows = () => within(screen.getByRole("table", { name: "Results to check" })).getAllByRole("row").slice(1);
const named = (to: string, from: string) => `${to}, GDPR, made from ${from}`;
const markName = (to: string, from: string) => `Mark it too: ${to} as GDPR, made from ${from}`;
const markButton = (to: string, from: string) => screen.getByRole("button", { name: markName(to, from) });
const lacksButton = (to: string, from: string) => screen.getByRole("button", { name: `Does not need it…: ${named(to, from)}` });
const takeBackButton = (to: string, from: string) => screen.getByRole("button", { name: `Take it back: ${named(to, from)}` });
/** The link of a row's result, where the keyboard goes when a row leaves. */
const resultLink = (at: number) => within(rows()[at]).getAllByRole("link")[0];
const elsewhereTitle = (to: string, from: string) => `Not saved: ${to}, GDPR, made from ${from}`;

/** An answer that the test gives when it wants to. */
function held() {
  let release: (response: Response) => void = () => {};
  const promise = new Promise<Response>((resolve) => {
    release = resolve;
  });
  return { promise, release: (status: number) => release(status === 204 ? new Response(null, { status }) : jsonResponse(status, { title: "no" })) };
}
const gates: { holding: boolean; answers: ReturnType<typeof held>[] }[] = [];
/** The list kept from answering while [holding]: [answers] has one for each request sent meanwhile, in their order. */
function heldList(backend: Server) {
  const gate = { holding: false, answers: [] as ReturnType<typeof held>[] };
  gates.push(gate);
  const route: MockRoute = {
    match: "/api/v1/lineage/checks",
    respond: (url) => {
      if (!gate.holding) return backend.list(url);
      const answer = held();
      gate.answers.push(answer);
      return answer.promise.then((response) => (response.ok ? backend.list(url) : response));
    },
  };
  return { gate, route };
}
/** As a browser may with a button that is disabled while it waits; happy-dom leaves the focus on it, and will not blur it. */
const loseTheKeyboard = () =>
  act(() => {
    const passing = document.body.appendChild(document.createElement("input"));
    passing.focus();
    passing.remove();
  });

beforeEach(() => {
  localStorage.setItem("hypatia.auth.token", "fake-token");
  vi.mocked(showSuccessToast).mockClear();
});
afterEach(async () => {
  // The list is read one request at a time: one that a failing test left unanswered would hold up every later test.
  for (const gate of gates.splice(0)) {
    gate.holding = false;
    for (const answer of gate.answers) answer.release(500);
  }
  await new Promise((resolve) => setTimeout(resolve, 0));
  vi.unstubAllGlobals();
});

describe("Results to check", () => {

  test("lists what is to check with the way to both columns and to the picture, for a person who is no administrator", async () => {
    const fetchMock = setup();
    renderPage();
    await table();
    expect(rows()).toHaveLength(2);
    expect(within(rows()[0]).getByText("GDPR")).toBeInTheDocument();
    expect(within(rows()[0]).getAllByRole("link").slice(0, 2).map((link) => [link.textContent, link.getAttribute("href")])).toEqual([
      [TO_A, "/assets/31"],
      [FROM_A, "/assets/11"],
    ]);
    const picture = within(rows()[0]).getByRole("link", { name: `Show in the picture: ${named(TO_A, FROM_A)}` });
    const address = new URL(picture.getAttribute("href")!, "http://x");
    expect(address.pathname).toBe("/lineage");
    expect(Object.fromEntries(address.searchParams)).toMatchObject({
      focusId: "3",
      colorBy: "classification",
      colorClassification: "gdpr",
      upstream: "3",
    });
    expect(markButton(TO_A, FROM_A)).toHaveTextContent("Mark it too");
    expect(lacksButton(TO_A, FROM_A)).toHaveTextContent("Does not need it…");
    expect(screen.getByText(/A result that only aggregates .* is not listed/)).toBeInTheDocument();
    expect(screen.queryByRole("columnheader", { name: "Decision" })).not.toBeInTheDocument();
    expect(Object.fromEntries(asked(fetchMock))).toEqual({ page: "1", pageSize: "20", state: "TO_CHECK" });
  });

  test("an opened link is what is asked, and leaves what the person remembers as it is", async () => {
    localStorage.setItem("hypatia.viewSettings.resultsToCheck.filter.classification", JSON.stringify("pci"));
    const fetchMock = setup(server([], [decided]));
    renderPage("/results-to-check?classification=gdpr&databaseId=1&state=EXEMPT");
    await table();
    expect(Object.fromEntries(asked(fetchMock))).toMatchObject({ classification: "gdpr", databaseId: "1", state: "EXEMPT" });
    expect(screen.getByRole("radio", { name: "Decided" })).toBeChecked();
    expect(screen.getByRole("button", { name: /^Filters/ })).toHaveTextContent("2");
    expect(localStorage.getItem("hypatia.viewSettings.resultsToCheck.filter.classification")).toBe('"pci"');
    expect(localStorage.getItem("hypatia.viewSettings.resultsToCheck.filter.state")).toBeNull();
  });

  test("the classification and the list chosen by the person are remembered", async () => {
    const user = userEvent.setup();
    const fetchMock = setup();
    renderPage();
    await table();
    await user.click(screen.getByRole("button", { name: /^Filters/ }));
    await user.click(screen.getByRole("combobox", { name: "Classification" }));
    await user.click(await screen.findByRole("option", { name: "PCI" }));
    await waitFor(() => expect(asked(fetchMock).get("classification")).toBe("pci"));
    await user.click(screen.getByRole("radio", { name: "Decided" }));
    await waitFor(() => expect(asked(fetchMock).get("state")).toBe("EXEMPT"));
    expect(localStorage.getItem("hypatia.viewSettings.resultsToCheck.filter.classification")).toBe('"pci"');
    expect(localStorage.getItem("hypatia.viewSettings.resultsToCheck.filter.state")).toBe('"EXEMPT"');
    expect(screen.getByTestId("location")).toHaveTextContent("classification=pci");
  });

  test.each([
    ["classification=nothing", "classification"],
    ["databaseId=99", "databaseId"],
  ])("a filter of a link that the catalog no longer has (%s) is left out and said", async (query, name) => {
    const fetchMock = setup();
    renderPage(`/results-to-check?${query}`);
    expect(await screen.findByText("Part of the link you opened no longer applies, so it was left out.")).toBeInTheDocument();
    await waitFor(() => expect(asked(fetchMock).get(name)).toBeNull());
  });

  test("one press marks the result, the row leaves and the keyboard goes to the row that took its place", async () => {
    const user = userEvent.setup();
    const backend = server();
    const answer = held();
    const fetchMock = setup(backend, [
      {
        method: "POST",
        match: "/api/v1/assets/metadata",
        respond: (url, init) => answer.promise.then(() => backend.mark(url, init)),
      },
    ]);
    renderPage();
    await table();
    await user.click(markButton(TO_A, FROM_A));
    await loseTheKeyboard();
    expect(document.body).toHaveFocus();
    await act(async () => answer.release(200));
    await waitFor(() => expect(rows()).toHaveLength(1));
    await waitFor(() => expect(resultLink(0)).toHaveFocus());
    expect(resultLink(0)).toHaveTextContent(TO_C);
    expect(sent(fetchMock, "POST")).toEqual([["/api/v1/assets/metadata", { assetIds: [31], addClassificationIds: [1] }]]);
    expect(showSuccessToast).toHaveBeenCalledWith("Result marked");
  });

  test.each([
    ["the first row after it that is still there", [first, second, third, fourth], TO_C],
    ["the last row before it where none is after it", [third, fourth, first, second], TO_D],
  ])("a mark that takes several rows leaves the keyboard on %s", async (_name, listed, result) => {
    const user = userEvent.setup();
    setup(server(listed));
    renderPage();
    await table();
    // Both sources of one result leave together.
    await user.click(markButton(TO_A, FROM_B));
    await waitFor(() => expect(rows()).toHaveLength(2));
    await waitFor(() => expect(document.activeElement).toHaveTextContent(result));
    expect(document.activeElement).toHaveAttribute("href", expect.stringMatching(/^\/assets\//));
  });

  test("the last row to leave gives the keyboard to the list, which says that there is nothing to check", async () => {
    const user = userEvent.setup();
    setup(server([first]));
    renderPage();
    await table();
    await user.click(markButton(TO_A, FROM_A));
    expect(await screen.findByText("Nothing to check")).toBeInTheDocument();
    await waitFor(() => expect(list()).toHaveFocus());
  });

  test("the last row of a page leads to the page before, and never says that there is nothing", async () => {
    const user = userEvent.setup();
    const many = Array.from({ length: 21 }, (_, i) => check(100 + i, `shop.public.a.s${i}`, 300 + i, `shop.public.b.r${i}`));
    const backend = server(many);
    const { gate, route } = heldList(backend);
    setup(backend, [route]);
    // Nothing kept of a page that is left, so that the page before has to be waited for.
    renderPage("/results-to-check", { queryClient: new QueryClient({ defaultOptions: { queries: { retry: false, gcTime: 0 } } }) });
    await table();
    await user.click(screen.getByRole("button", { name: "Next page" }));
    await waitFor(() => expect(rows()).toHaveLength(1));
    gate.holding = true;
    await user.click(markButton("shop.public.b.r20", "shop.public.a.s20"));
    await waitFor(() => expect(gate.answers).toHaveLength(1));
    await act(async () => gate.answers[0].release(200));
    // The page past the end has answered and the one before has not.
    await waitFor(() => expect(gate.answers).toHaveLength(2));
    expect(screen.queryByRole("table")).not.toBeInTheDocument();
    expect(screen.queryByText("Nothing to check")).not.toBeInTheDocument();
    await waitFor(() => expect(list()).toHaveFocus());
    await act(async () => gate.answers[1].release(200));
    await waitFor(() => expect(rows()).toHaveLength(20));
    expect(list()).toHaveFocus();
  });

  test("the rows of one list are not shown under the other while that one is on its way", async () => {
    const user = userEvent.setup();
    const backend = server([first], [decided]);
    const { gate, route } = heldList(backend);
    setup(backend, [route]);
    renderPage();
    await table();
    gate.holding = true;
    await user.click(screen.getByRole("radio", { name: "Decided" }));
    await waitFor(() => expect(gate.answers).toHaveLength(1));
    expect(screen.queryByRole("table")).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /^Mark it too/ })).not.toBeInTheDocument();
    await act(async () => gate.answers[0].release(200));
    expect(await screen.findByRole("button", { name: /^Take it back/ })).toBeInTheDocument();
  });

  test.each([200, 500])(
    "one read of the list is under way at a time, one overtaken meanwhile is never sent, and a %i of the earlier holds up nothing",
    async (status) => {
      const user = userEvent.setup();
      const backend = server([first, third, fourth]);
      const { gate, route } = heldList(backend);
      const fetchMock = setup(backend, [route]);
      renderPage();
      await table();
      const before = listCalls(fetchMock).length;
      gate.holding = true;
      // Three marks, each of which reads the list again while the read of the first is unanswered.
      for (const [to, from] of [
        [TO_A, FROM_A],
        [TO_C, FROM_C],
        [TO_D, "shop.public.orders.fax"],
      ]) {
        await user.click(markButton(to, from));
        await waitFor(() => expect(backend.state.toCheck.some((row) => row.to.path === to)).toBe(false));
      }
      await act(() => new Promise((resolve) => setTimeout(resolve, 20)));
      expect(listCalls(fetchMock)).toHaveLength(before + 1);
      gate.holding = false;
      await act(async () => gate.answers[0].release(status));
      expect(await screen.findByText("Nothing to check")).toBeInTheDocument();
      expect(listCalls(fetchMock)).toHaveLength(before + 2);
      expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    },
  );

  test("a filter changed on a later page asks for the first page only, not for the page that is left first", async () => {
    const user = userEvent.setup();
    const many = Array.from({ length: 21 }, (_, i) => check(100 + i, `shop.public.a.s${i}`, 300 + i, `shop.public.b.r${i}`));
    const fetchMock = setup(server(many, [decided]));
    renderPage();
    await table();
    await user.click(screen.getByRole("button", { name: "Next page" }));
    await waitFor(() => expect(rows()).toHaveLength(1));
    const before = listCalls(fetchMock).length;
    await user.click(screen.getByRole("radio", { name: "Decided" }));
    expect(await screen.findByRole("button", { name: /^Take it back/ })).toBeInTheDocument();
    expect(listCalls(fetchMock).slice(before)).toEqual(["/api/v1/lineage/checks?state=EXEMPT&page=1&pageSize=20"]);
  });

  test("a failure is said in its row, gives the keyboard back to the button, and reads nothing again for a 500", async () => {
    const user = userEvent.setup();
    const answer = held();
    const fetchMock = setup(server(), [{ method: "POST", match: "/api/v1/assets/metadata", respond: () => answer.promise }]);
    renderPage();
    await table();
    const before = listCalls(fetchMock).length;
    await user.click(markButton(TO_A, FROM_A));
    await loseTheKeyboard();
    await act(async () => answer.release(500));
    expect(await within(rows()[0]).findByRole("alert")).toHaveTextContent("Save failed (500)");
    await waitFor(() => expect(markButton(TO_A, FROM_A)).toHaveFocus());
    expect(within(rows()[1]).queryByRole("alert")).not.toBeInTheDocument();
    expect(screen.getAllByRole("alert")).toHaveLength(1);
    expect(listCalls(fetchMock)).toHaveLength(before);
  });

  test("each row keeps its own failure, and only its own retry takes it away", async () => {
    const user = userEvent.setup();
    const backend = server();
    let failing = true;
    setup(backend, [
      {
        method: "POST",
        match: "/api/v1/assets/metadata",
        respond: (url, init) => (failing ? jsonResponse(500, { title: "no" }) : backend.mark(url, init)),
      },
    ]);
    renderPage();
    await table();
    await user.click(markButton(TO_A, FROM_A));
    await within(rows()[0]).findByRole("alert");
    await user.click(markButton(TO_C, FROM_C));
    await within(rows()[1]).findByRole("alert");
    expect(within(rows()[0]).getByRole("alert")).toBeInTheDocument();
    failing = false;
    await user.click(markButton(TO_C, FROM_C));
    await waitFor(() => expect(rows()).toHaveLength(1));
    expect(screen.getAllByRole("alert")).toHaveLength(1);
    expect(within(rows()[0]).getByRole("alert")).toHaveTextContent("Save failed (500)");
    await user.click(markButton(TO_A, FROM_A));
    await waitFor(() => expect(screen.queryByRole("alert")).not.toBeInTheDocument());
  });

  test("a mark from another row of the same result settles the failure of the first", async () => {
    const user = userEvent.setup();
    const backend = server([first, second]);
    let failing = true;
    setup(backend, [
      {
        method: "POST",
        match: "/api/v1/assets/metadata",
        respond: (url, init) => (failing ? jsonResponse(500, { title: "no" }) : backend.mark(url, init)),
      },
    ]);
    renderPage();
    await table();
    await user.click(markButton(TO_A, FROM_A));
    await within(rows()[0]).findByRole("alert");
    failing = false;
    await user.click(markButton(TO_A, FROM_B));
    expect(await screen.findByText("Nothing to check")).toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test.each([
    [500, "Save failed (500)"],
    [409, "this has been decided already"],
  ])("closing a dialog that failed with a %i brings back what the mark of the same row failed at", async (status, message) => {
    const user = userEvent.setup();
    const backend = server();
    setup(backend, [
      { method: "POST", match: "/api/v1/assets/metadata", respond: () => jsonResponse(503, { title: "no" }) },
      {
        method: "POST",
        match: "/api/v1/lineage/exemptions",
        respond: () => {
          if (status === 409) backend.state.toCheck = [third];
          return jsonResponse(status, { title: "no" });
        },
      },
    ]);
    renderPage("/results-to-check", { portals: true });
    await table();
    await user.click(markButton(TO_A, FROM_A));
    await within(rows()[0]).findByRole("alert");
    await user.click(lacksButton(TO_A, FROM_A));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Save" }));
    expect(await within(dialog).findByRole("alert")).toHaveTextContent(message);
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    const said = screen.getByRole("alert");
    expect(said).toHaveTextContent("Save failed (503)");
    await user.click(within(said).getByRole("button", { name: "Dismiss this note" }));
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("dismissing the failure of a row leaves the keyboard in that row", async () => {
    const user = userEvent.setup();
    setup(server(), [{ method: "POST", match: "/api/v1/assets/metadata", respond: () => jsonResponse(500, { title: "no" }) }]);
    renderPage();
    await table();
    await user.click(markButton(TO_C, FROM_C));
    await user.click(await within(rows()[1]).findByRole("button", { name: "Dismiss this note" }));
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(resultLink(1)).toHaveFocus();
  });

  test.each([
    [404, "The result is no longer in the catalog."],
    [409, "Save failed (409)"],
    [400, "Either the classification no longer exists"],
  ])("a %i that takes the row away reads the list again and is said above it, named by its row", async (status, message) => {
    const user = userEvent.setup();
    const backend = server();
    const fetchMock = setup(backend, [
      {
        method: "POST",
        match: "/api/v1/assets/metadata",
        respond: () => {
          backend.state.toCheck = [third];
          return jsonResponse(status, { title: "no" });
        },
      },
    ]);
    renderPage();
    await table();
    const before = listCalls(fetchMock).length;
    await user.click(markButton(TO_A, FROM_A));
    await waitFor(() => expect(rows()).toHaveLength(1));
    expect(listCalls(fetchMock)).toHaveLength(before + 1);
    const said = screen.getByRole("alert");
    expect(said).toHaveTextContent(elsewhereTitle(TO_A, FROM_A));
    expect(said).toHaveTextContent(message);
    await waitFor(() => expect(resultLink(0)).toHaveFocus());
    await user.click(within(said).getByRole("button", { name: "Dismiss this note" }));
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(list()).toHaveFocus();
  });

  test("a failure of a row that another filter took off the screen is still said", async () => {
    const user = userEvent.setup();
    const answer = held();
    setup(server([first], []), [{ method: "POST", match: "/api/v1/assets/metadata", respond: () => answer.promise }]);
    renderPage();
    await table();
    await user.click(markButton(TO_A, FROM_A));
    await user.click(screen.getByRole("radio", { name: "Decided" }));
    expect(await screen.findByText("No decisions yet")).toBeInTheDocument();
    await act(async () => answer.release(500));
    expect(await screen.findByRole("alert")).toHaveTextContent(elsewhereTitle(TO_A, FROM_A));
  });

  test("while a row is marked it cannot be said not to need it, and the other row can", async () => {
    const user = userEvent.setup();
    const answer = held();
    setup(server(), [{ method: "POST", match: "/api/v1/assets/metadata", respond: () => answer.promise }]);
    renderPage();
    await table();
    await user.click(markButton(TO_A, FROM_A));
    expect(lacksButton(TO_A, FROM_A)).toBeDisabled();
    expect(lacksButton(TO_C, FROM_C)).toBeEnabled();
    expect(markButton(TO_C, FROM_C)).toBeEnabled();
    await act(async () => answer.release(500));
    await waitFor(() => expect(lacksButton(TO_A, FROM_A)).toBeEnabled());
  });

  test("the dialog names the row it was opened for, whatever the list shows meanwhile", async () => {
    const user = userEvent.setup();
    const backend = server();
    const answer = held();
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const fetchMock = setup(backend, [{ method: "POST", match: "/api/v1/lineage/exemptions", respond: () => answer.promise }]);
    renderPage("/results-to-check", { portals: true, queryClient });
    await table();
    await user.click(lacksButton(TO_A, FROM_A));
    const dialog = await screen.findByRole("dialog", { name: `${TO_A} does not need GDPR` });
    // The list moves under it.
    backend.state.toCheck = [third];
    await act(() => queryClient.invalidateQueries({ queryKey: ["graph"] }));
    await waitFor(() => expect(screen.getAllByRole("row", { hidden: true })).toHaveLength(2));
    expect(dialog).toHaveAccessibleName(`${TO_A} does not need GDPR`);
    expect(dialog).toHaveTextContent(`for the source ${FROM_A} only`);
    await user.type(within(dialog).getByRole("textbox", { name: "Why (optional)" }), "A yes or no.");
    await user.click(within(dialog).getByRole("button", { name: "Save" }));
    expect(sent(fetchMock, "POST")).toEqual([
      ["/api/v1/lineage/exemptions", { fromId: 11, toId: 31, classificationId: 1, note: "A yes or no." }],
    ]);
  });

  test("while a row's decision is saved it cannot be marked, and the other row can", async () => {
    const user = userEvent.setup();
    const answer = held();
    setup(server(), [{ method: "POST", match: "/api/v1/lineage/exemptions", respond: () => answer.promise }]);
    renderPage("/results-to-check", { portals: true });
    await table();
    await user.click(lacksButton(TO_A, FROM_A));
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Save" }));
    expect(screen.getByRole("button", { name: markName(TO_A, FROM_A), hidden: true })).toBeDisabled();
    expect(screen.getByRole("button", { name: markName(TO_C, FROM_C), hidden: true })).toBeEnabled();
    await act(async () => answer.release(500));
    await screen.findByRole("alert");
  });

  test("a decision that failed and then went through leaves nothing said", async () => {
    const user = userEvent.setup();
    const backend = server();
    let failing = true;
    setup(backend, [
      {
        method: "POST",
        match: "/api/v1/lineage/exemptions",
        respond: (url, init) => (failing ? jsonResponse(500, { title: "no" }) : backend.exemptIt(url, init)),
      },
    ]);
    renderPage("/results-to-check", { portals: true });
    await table();
    await user.click(lacksButton(TO_A, FROM_A));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Save" }));
    expect(await within(dialog).findByRole("alert")).toHaveTextContent("Save failed (500)");
    failing = false;
    await user.click(within(dialog).getByRole("button", { name: "Save" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    await waitFor(() => expect(rows()).toHaveLength(1));
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("a decision saved in the dialog takes the row away and leaves the keyboard on the next", async () => {
    const user = userEvent.setup();
    const backend = server();
    setup(backend);
    renderPage("/results-to-check", { portals: true });
    await table();
    await user.click(lacksButton(TO_A, FROM_A));
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Save" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    await waitFor(() => expect(rows()).toHaveLength(1));
    await waitFor(() => expect(resultLink(0)).toHaveFocus());
    expect(showSuccessToast).toHaveBeenCalledWith("Taken off the results to check");
  });

  test("closing the dialog without saving gives the keyboard back to the button that opened it", async () => {
    const user = userEvent.setup();
    const fetchMock = setup();
    renderPage("/results-to-check", { portals: true });
    await table();
    const opener = lacksButton(TO_C, FROM_C);
    await user.click(opener);
    fireEvent.keyDown(within(await screen.findByRole("dialog")).getByRole("button", { name: "Cancel" }), { key: "Escape" });
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    await waitFor(() => expect(opener).toHaveFocus());
    expect(sent(fetchMock, "POST")).toEqual([]);
  });

  test("a decision somebody else made first is said in the dialog, and closing it leaves the keyboard in the list", async () => {
    const user = userEvent.setup();
    const backend = server();
    setup(backend, [
      {
        method: "POST",
        match: "/api/v1/lineage/exemptions",
        respond: () => {
          backend.state.toCheck = [third];
          return jsonResponse(409, { title: "no" });
        },
      },
    ]);
    renderPage("/results-to-check", { portals: true });
    await table();
    await user.click(lacksButton(TO_A, FROM_A));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Save" }));
    expect(await within(dialog).findByRole("alert")).toHaveTextContent("this has been decided already");
    await waitFor(() => expect(screen.getAllByRole("row", { hidden: true })).toHaveLength(2));
    // Said in the dialog, so not behind it too.
    expect(screen.getAllByRole("alert", { hidden: true })).toHaveLength(1);
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    await waitFor(() => expect(resultLink(0)).toHaveFocus());
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("the decided ones say why, as plain text, and by whom, and are taken back after a confirmation", async () => {
    const user = userEvent.setup();
    const backend = server([], [decided]);
    const fetchMock = setup(backend);
    renderPage("/results-to-check?state=EXEMPT", { portals: true });
    await table();
    expect(screen.getByRole("columnheader", { name: "Decision" })).toBeInTheDocument();
    expect(rows()[0]).toHaveTextContent("Reason: Only **yes** or no.");
    expect(rows()[0]).toHaveTextContent("Who decided: Alice, ");
    expect(screen.queryByRole("button", { name: /^Mark it too/ })).not.toBeInTheDocument();
    await user.click(takeBackButton(TO_C, FROM_C));
    const dialog = await screen.findByRole("dialog", { name: "Take the decision back?" });
    expect(dialog).toHaveTextContent(`${TO_C} will be listed again as a result to check for GDPR`);
    await user.click(within(dialog).getByRole("button", { name: "Take it back" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(await screen.findByText("No decisions yet")).toBeInTheDocument();
    await waitFor(() => expect(list()).toHaveFocus());
    expect(sent(fetchMock, "DELETE")).toEqual([["/api/v1/lineage/exemptions/7", null]]);
    expect(showSuccessToast).toHaveBeenCalledWith("Back among the results to check");
  });

  test("a decision found gone is not offered again, and closing leaves the keyboard in the list", async () => {
    const user = userEvent.setup();
    const backend = server([], [decided]);
    setup(backend, [
      {
        method: "DELETE",
        match: "/api/v1/lineage/exemptions/7",
        respond: () => {
          backend.state.exempt = [];
          return jsonResponse(404, { title: "no" });
        },
      },
    ]);
    renderPage("/results-to-check?state=EXEMPT", { portals: true });
    await table();
    await user.click(takeBackButton(TO_C, FROM_C));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Take it back" }));
    expect(await within(dialog).findByRole("alert")).toHaveTextContent("the decision is not there any more");
    expect(within(dialog).getByRole("button", { name: "Take it back" })).toBeDisabled();
    expect(await screen.findByText("No decisions yet")).toBeInTheDocument();
    // The list no longer has the row: what was asked keeps its name.
    expect(dialog).toHaveTextContent(`${TO_C} will be listed again as a result to check for GDPR`);
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(list()).toHaveFocus());
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("a decision in a database that is being imported can be taken back again from the same dialog", async () => {
    const user = userEvent.setup();
    const busy = () => jsonResponse(409, { type: "urn:hypatia:database-busy", status: 409, databases: ["billing"] });
    setup(server([], [decided]), [{ method: "DELETE", match: "/api/v1/lineage/exemptions/7", respond: busy }]);
    renderPage("/results-to-check?state=EXEMPT", { portals: true });
    await table();
    await user.click(takeBackButton(TO_C, FROM_C));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Take it back" }));
    expect(await within(dialog).findByRole("alert")).toHaveTextContent("“billing” is being imported or changed, so this request changed nothing");
    expect(within(dialog).getByRole("button", { name: "Take it back" })).toBeEnabled();
  });

  test("a decision that could not be taken back stays, with the keyboard on the button that asks again", async () => {
    const user = userEvent.setup();
    const answer = held();
    setup(server([], [decided]), [{ method: "DELETE", match: "/api/v1/lineage/exemptions/7", respond: () => answer.promise }]);
    renderPage("/results-to-check?state=EXEMPT", { portals: true });
    await table();
    const opener = takeBackButton(TO_C, FROM_C);
    await user.click(opener);
    const dialog = await screen.findByRole("dialog");
    const confirm = within(dialog).getByRole("button", { name: "Take it back" });
    await user.click(confirm);
    await loseTheKeyboard();
    await act(async () => answer.release(500));
    expect(await within(dialog).findByRole("alert")).toHaveTextContent("Save failed (500)");
    await waitFor(() => expect(confirm).toHaveFocus());
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(opener).toHaveFocus());
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("the decisions that no longer apply are the third choice, kept in the address", async () => {
    const user = userEvent.setup();
    const fetchMock = setup(server([first], [], [silent]));
    renderPage();
    await table();
    await user.click(screen.getByRole("radio", { name: "No longer applies" }));
    await waitFor(() => expect(screen.getByRole("columnheader", { name: "Decision" })).toBeInTheDocument());
    expect(screen.getByRole("radio", { name: "No longer applies" })).toBeChecked();
    expect(screen.getByTestId("location")).toHaveTextContent("state=SILENT");
    expect(Object.fromEntries(asked(fetchMock))).toEqual({ page: "1", pageSize: "20", state: "SILENT" });
  });

  test.each([
    ["COLUMN_REMOVED", "No longer applies: one of the two columns is no longer in its database."],
    ["NO_FLOW", "No longer applies: the result is no longer made from this source, or only as an aggregate."],
    ["RESULT_MARKED", "No longer applies: the result has the classification now."],
    ["SOURCE_UNMARKED", "No longer applies: the source no longer has the classification."],
  ] as const)("a decision that says nothing because of %s says so, with its reason and who, and offers only to be cleared", async (silentBecause, why) => {
    setup(server([], [], [{ ...silent, silentBecause }]));
    renderPage("/results-to-check?state=SILENT");
    await table();
    expect(rows()[0]).toHaveTextContent(why);
    expect(rows()[0]).toHaveTextContent("Reason: Only **yes** or no.");
    expect(rows()[0]).toHaveTextContent("Who decided: Alice, ");
    const clear = within(rows()[0]).getByRole("button", { name: `Clear the decision: ${named(TO_C, FROM_C)}` });
    expect(clear).toHaveTextContent("Clear the decision");
    // Nothing to mark, to tick or to show: the picture draws nothing of it.
    expect(within(rows()[0]).getAllByRole("button")).toEqual([clear]);
    expect(screen.queryByRole("link", { name: /^Show in the picture/ })).not.toBeInTheDocument();
    expect(screen.queryByRole("checkbox")).not.toBeInTheDocument();
  });

  test("a decision that no longer applies is cleared after a confirmation of its own", async () => {
    const user = userEvent.setup();
    const fetchMock = setup(server([], [], [silent]));
    renderPage("/results-to-check?state=SILENT", { portals: true });
    await table();
    await user.click(screen.getByRole("button", { name: `Clear the decision: ${named(TO_C, FROM_C)}` }));
    const dialog = await screen.findByRole("dialog", { name: "Clear the decision?" });
    expect(dialog).toHaveTextContent(
      `The decision that ${TO_C} does not need GDPR no longer applies, so the results to check stay as they are. Any reason written for it goes with it.`,
    );
    expect(dialog).not.toHaveTextContent("will be listed again");
    await user.click(within(dialog).getByRole("button", { name: "Clear the decision" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(await screen.findByText("No decision that no longer applies")).toBeInTheDocument();
    await waitFor(() => expect(list()).toHaveFocus());
    expect(sent(fetchMock, "DELETE")).toEqual([["/api/v1/lineage/exemptions/7?onlySilent=true", null]]);
    expect(showSuccessToast).toHaveBeenCalledExactlyOnceWith("Decision cleared");
  });

  test("a decision that applies again is kept: it is said why, not offered again, and the list is read again", async () => {
    const user = userEvent.setup();
    const backend = server([], [], [silent]);
    const fetchMock = setup(backend, [
      {
        method: "DELETE",
        match: "/api/v1/lineage/exemptions/7",
        respond: () => {
          // Somebody took the mark off the result meanwhile: the decision applies again.
          backend.state.silent = [];
          backend.state.exempt = [decided];
          return jsonResponse(409, { status: 409, type: "urn:hypatia:lineage-decision-applies", detail: "secret words" });
        },
      },
    ]);
    renderPage("/results-to-check?state=SILENT", { portals: true });
    await table();
    await user.click(screen.getByRole("button", { name: `Clear the decision: ${named(TO_C, FROM_C)}` }));
    const dialog = await screen.findByRole("dialog", { name: "Clear the decision?" });
    const reads = listCalls(fetchMock).length;
    await user.click(within(dialog).getByRole("button", { name: "Clear the decision" }));
    const alert = await within(dialog).findByRole("alert");
    expect(alert).toHaveTextContent("The decision could not be cleared");
    expect(alert).toHaveTextContent("The decision applies again, so it was kept. To remove it all the same, take it back in the list “Decided”.");
    expect(dialog).not.toHaveTextContent("secret");
    expect(within(dialog).getByRole("button", { name: "Clear the decision" })).toBeDisabled();
    expect(listCalls(fetchMock).length).toBeGreaterThan(reads);
    // The row has left this list, and the dialog still speaks of what it was opened for.
    expect(await screen.findByText("No decision that no longer applies")).toBeInTheDocument();
    expect(dialog).toHaveTextContent(`The decision that ${TO_C} does not need GDPR no longer applies`);
    expect(alert).toHaveTextContent("The decision applies again");
    expect(sent(fetchMock, "DELETE")).toEqual([["/api/v1/lineage/exemptions/7?onlySilent=true", null]]);
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(list()).toHaveFocus());
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(showSuccessToast).not.toHaveBeenCalled();
  });

  test.each([
    [500, "Save failed (500)"],
    [404, "the decision is not there any more"],
  ])("a decision whose clearing is refused with %i says so under its own title", async (status, message) => {
    const user = userEvent.setup();
    setup(server([], [], [silent]), [
      { method: "DELETE", match: "/api/v1/lineage/exemptions/7", respond: () => jsonResponse(status, { title: "no" }) },
    ]);
    renderPage("/results-to-check?state=SILENT", { portals: true });
    await table();
    await user.click(screen.getByRole("button", { name: `Clear the decision: ${named(TO_C, FROM_C)}` }));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Clear the decision" }));
    const alert = await within(dialog).findByRole("alert");
    expect(alert).toHaveTextContent("The decision could not be cleared");
    expect(alert).toHaveTextContent(message);
    expect(showSuccessToast).not.toHaveBeenCalled();
  });

  test.each([
    ["", "Nothing to check"],
    ["?classification=gdpr", "No result to check matches these filters."],
    ["?state=EXEMPT", "No decisions yet"],
    ["?state=EXEMPT&databaseId=1", "No decision matches these filters."],
    ["?state=SILENT", "No decision that no longer applies"],
    ["?state=SILENT&databaseId=1", "No decision that no longer applies matches these filters."],
  ])("an empty list opened with %j says %j and why aggregated results are not listed", async (query, text) => {
    setup(server([], []));
    renderPage(`/results-to-check${query}`);
    expect(await screen.findByText(text)).toBeInTheDocument();
    expect(screen.getAllByText(/aggregate/).length).toBeGreaterThan(0);
    // Where nothing is left to check, it may be because everything was decided: it says where those are.
    if (!query.includes("state=")) expect(screen.getByText(/are under “Decided”/)).toBeInTheDocument();
    // Among the decisions that apply, it says where the others are.
    if (query.includes("EXEMPT")) expect(screen.getByText(/is under “No longer applies”/)).toBeInTheDocument();
  });

  test.each([
    ["", "Narrow it in the filters: choose a classification, a database, or both."],
    ["?classification=gdpr", "Narrow it further in the filters: choose a database too."],
    ["?databaseId=1", "Narrow it further in the filters: choose a classification too."],
    ["?classification=gdpr&databaseId=1", "although it is narrowed to one classification and one database. Try again in a moment."],
  ])("a list opened with %j that takes too long says what still narrows it, and can be asked again", async (query, advice) => {
    const user = userEvent.setup();
    const backend = server();
    let slow = true;
    setup(backend, [{ match: "/api/v1/lineage/checks", respond: (url) => (slow ? jsonResponse(400, { title: "slow" }) : backend.list(url)) }]);
    renderPage(`/results-to-check${query}`);
    const said = await screen.findByRole("alert");
    expect(said).toHaveTextContent("Reading the list takes too much time or disk space");
    expect(said).toHaveTextContent(advice);
    expect(screen.queryByText("Nothing to check")).not.toBeInTheDocument();
    slow = false;
    await user.click(within(said).getByRole("button", { name: "Try again" }));
    await table();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("a busy list says to try again, and the keyboard stays with the list when the button leaves", async () => {
    const user = userEvent.setup();
    const backend = server();
    let busy = true;
    setup(backend, [{ match: "/api/v1/lineage/checks", respond: (url) => (busy ? jsonResponse(429, { title: "busy" }) : backend.list(url)) }]);
    renderPage();
    expect(await screen.findByRole("alert")).toHaveTextContent("The list is being read too often right now. Try again in a moment.");
    busy = false;
    await user.click(screen.getByRole("button", { name: "Try again" }));
    await table();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    await waitFor(() => expect(list()).toHaveFocus());
  });
});

// A browser fades a dialog out, and the keyboard is still inside it while the list has already lost the row. The other tests
// take a dialog away at once, which hides who has to move the keyboard.
describe("Results to check, with a dialog that fades out", () => {
  const matchMedia = window.matchMedia;
  beforeEach(() => {
    window.matchMedia = (query: string) => ({ ...matchMedia(query), matches: false, addEventListener: () => {}, removeEventListener: () => {} });
  });
  afterEach(async () => {
    // No timer of a transition may outlive the page.
    await act(() => new Promise((resolve) => setTimeout(resolve, 400)));
    window.matchMedia = matchMedia;
  });
  const dialogGone = () => waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument(), { timeout: 3000 });

  test("saving a decision leaves the keyboard on the next row", async () => {
    const user = userEvent.setup();
    setup();
    renderPage("/results-to-check", { portals: true });
    await table();
    await user.click(lacksButton(TO_A, FROM_A));
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Save" }));
    await dialogGone();
    await waitFor(() => expect(resultLink(0)).toHaveFocus());
    expect(rows()).toHaveLength(1);
  });

  test("closing after the row has left leaves the keyboard on the row in its place", async () => {
    const user = userEvent.setup();
    const backend = server();
    setup(backend, [
      {
        method: "POST",
        match: "/api/v1/lineage/exemptions",
        respond: () => {
          backend.state.toCheck = [third];
          return jsonResponse(409, { title: "no" });
        },
      },
    ]);
    renderPage("/results-to-check", { portals: true });
    await table();
    await user.click(lacksButton(TO_A, FROM_A));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Save" }));
    await within(dialog).findByRole("alert");
    await waitFor(() => expect(screen.getAllByRole("row", { hidden: true })).toHaveLength(2));
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await dialogGone();
    await waitFor(() => expect(resultLink(0)).toHaveFocus());
  });

  // The row before it leaves along with the one asked about, so its place in the list is another's by then.
  test.each([
    ["saving", 201],
    ["closing after a refusal", 409],
  ])("%s, with a row before it gone too, leaves the keyboard on the row that was next", async (_name, status) => {
    const user = userEvent.setup();
    const backend = server([first, second, third, fourth]);
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    setup(backend, [
      {
        method: "POST",
        match: "/api/v1/lineage/exemptions",
        respond: () => {
          backend.state.toCheck = [third, fourth];
          return jsonResponse(status, { title: "no" });
        },
      },
    ]);
    renderPage("/results-to-check", { portals: true, queryClient });
    await table();
    await user.click(lacksButton(TO_A, FROM_B));
    const dialog = await screen.findByRole("dialog");
    // The row before goes while the dialog is open.
    backend.state.toCheck = [second, third, fourth];
    await act(() => queryClient.invalidateQueries({ queryKey: ["graph"] }));
    await waitFor(() => expect(screen.getAllByRole("row", { hidden: true })).toHaveLength(4));
    await user.click(within(dialog).getByRole("button", { name: "Save" }));
    if (status === 409) {
      await within(dialog).findByRole("alert");
      await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    }
    await dialogGone();
    expect(rows()).toHaveLength(2);
    await waitFor(() => expect(resultLink(0)).toHaveFocus());
  });

  test("taking a decision back, with a row before it gone too, leaves the keyboard on the row that was next", async () => {
    const user = userEvent.setup();
    const rowOf = (from: LineageCheck, exemptionId: number) => ({ ...from, exemptionId, exemptedAt: 1_700_000_000_000 });
    const exempt = [rowOf(first, 8), rowOf(second, 7), rowOf(third, 9), rowOf(fourth, 10)];
    const backend = server([], exempt);
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    setup(backend, [
      {
        method: "DELETE",
        match: "/api/v1/lineage/exemptions/7",
        respond: () => {
          backend.state.exempt = exempt.slice(2);
          return new Response(null, { status: 204 });
        },
      },
    ]);
    renderPage("/results-to-check?state=EXEMPT", { portals: true, queryClient });
    await table();
    await user.click(takeBackButton(TO_A, FROM_B));
    const dialog = await screen.findByRole("dialog");
    backend.state.exempt = exempt.slice(1);
    await act(() => queryClient.invalidateQueries({ queryKey: ["graph"] }));
    await waitFor(() => expect(screen.getAllByRole("row", { hidden: true })).toHaveLength(4));
    await user.click(within(dialog).getByRole("button", { name: "Take it back" }));
    await dialogGone();
    expect(rows()).toHaveLength(2);
    await waitFor(() => expect(resultLink(0)).toHaveFocus());
  });

  test("taking the last decision back leaves the keyboard on the list", async () => {
    const user = userEvent.setup();
    setup(server([], [decided]));
    renderPage("/results-to-check?state=EXEMPT", { portals: true });
    await table();
    await user.click(takeBackButton(TO_C, FROM_C));
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Take it back" }));
    await dialogGone();
    await waitFor(() => expect(list()).toHaveFocus());
  });
});

describe("Results to check, several rows at once", () => {
  const pci = classificationRef({ id: 2, key: "pci", name: "PCI" });
  /** The result of `first` again, for another classification. */
  const firstAsPci = check(11, FROM_A, 31, TO_A, { classification: pci });
  const many = (count: number) => Array.from({ length: count }, (_, i) => check(1000 + i, `shop.public.a.s${i}`, 3000 + i, `shop.public.b.r${i}`));

  const tick = (to: string, from: string, name = "GDPR") =>
    screen.getByRole("checkbox", { name: `Select ${to}, made from ${from}, for ${name}` });
  const tickPage = () => screen.getByRole("checkbox", { name: "Select all rows on this page" });
  const bar = () => screen.queryByRole("region", { name: "Bulk actions" });
  const markAll = () => screen.getByRole("button", { name: "Mark the results too" });
  /** The dialog that asks before all of them are marked. */
  const askToMark = async (user: ReturnType<typeof userEvent.setup>) => {
    await user.click(markAll());
    return screen.findByRole("dialog", { name: "Mark the selected results" });
  };

  test("a row or a whole page is ticked, and the bar says how many until none is", async () => {
    const user = userEvent.setup();
    setup();
    renderPage();
    await table();
    expect(bar()).not.toBeInTheDocument();
    await user.click(tick(TO_A, FROM_A));
    expect(bar()).toHaveTextContent("1 selected");
    expect(tickPage()).toBePartiallyChecked();
    await user.click(tickPage());
    expect(bar()).toHaveTextContent("2 selected");
    expect(tickPage()).toBeChecked();
    expect(tick(TO_C, FROM_C)).toBeChecked();
    await user.click(tickPage());
    expect(bar()).not.toBeInTheDocument();
    expect(tick(TO_C, FROM_C)).not.toBeChecked();
    await user.click(tick(TO_C, FROM_C));
    await user.click(screen.getByRole("button", { name: "Clear selection" }));
    expect(bar()).not.toBeInTheDocument();
    await waitFor(() => expect(list()).toHaveFocus());
  });

  test("another page, page size, filter or list empties the selection, and going back does not bring it back", async () => {
    const user = userEvent.setup();
    setup(server(many(21), [decided]));
    renderPage();
    await table();
    const pickFirst = async () => {
      await user.click(tick("shop.public.b.r0", "shop.public.a.s0"));
      expect(bar()).toHaveTextContent("1 selected");
    };
    const onFirstPage = async () => {
      await waitFor(() => expect(tick("shop.public.b.r0", "shop.public.a.s0")).toBeEnabled());
      expect(tick("shop.public.b.r0", "shop.public.a.s0")).not.toBeChecked();
      expect(bar()).not.toBeInTheDocument();
    };

    await pickFirst();
    await user.click(screen.getByRole("button", { name: "Next page" }));
    await waitFor(() => expect(rows()).toHaveLength(1));
    expect(bar()).not.toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Previous page" }));
    await onFirstPage();

    await pickFirst();
    await user.click(screen.getByRole("combobox", { name: "Rows per page" }));
    await user.click(await screen.findByRole("option", { name: /^40/ }));
    await waitFor(() => expect(rows()).toHaveLength(21));
    expect(bar()).not.toBeInTheDocument();
    await user.click(screen.getByRole("combobox", { name: "Rows per page" }));
    await user.click(await screen.findByRole("option", { name: /^20/ }));
    await waitFor(() => expect(rows()).toHaveLength(20));
    await onFirstPage();

    await pickFirst();
    await user.click(screen.getByRole("radio", { name: "Decided" }));
    expect(await screen.findByRole("button", { name: /^Take it back/ })).toBeInTheDocument();
    expect(bar()).not.toBeInTheDocument();
    expect(screen.queryByRole("checkbox")).not.toBeInTheDocument();
    await user.click(screen.getByRole("radio", { name: "To check" }));
    await onFirstPage();

    await pickFirst();
    await user.click(screen.getByRole("button", { name: /^Filters/ }));
    await user.click(screen.getByRole("combobox", { name: "Classification" }));
    await user.click(await screen.findByRole("option", { name: "PCI" }));
    await waitFor(() => expect(bar()).not.toBeInTheDocument());
    await user.click(screen.getByRole("combobox", { name: "Classification" }));
    await user.click(await screen.findByRole("option", { name: "GDPR" }));
    await onFirstPage();
  });

  test("a ticked row that an answer no longer has is unticked, and the run does not send it", async () => {
    const user = userEvent.setup();
    const backend = server();
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const fetchMock = setup(backend);
    renderPage("/results-to-check", { portals: true, queryClient });
    await table();
    await user.click(tickPage());
    // Somebody else has decided about the second meanwhile.
    backend.state.toCheck = [first];
    await act(() => queryClient.invalidateQueries({ queryKey: ["graph"] }));
    await waitFor(() => expect(rows()).toHaveLength(1));
    expect(bar()).toHaveTextContent("1 selected");
    const dialog = await askToMark(user);
    await user.click(within(dialog).getByRole("button", { name: "Mark the results too" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(sent(fetchMock, "POST")).toEqual([["/api/v1/assets/metadata", { assetIds: [31], addClassificationIds: [1] }]]);
  });

  test("a row that left the list and came back is not ticked again", async () => {
    const user = userEvent.setup();
    const backend = server();
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    setup(backend);
    renderPage("/results-to-check", { queryClient });
    await table();
    await user.click(tickPage());
    const readAgain = async (listed: LineageCheck[]) => {
      backend.state.toCheck = listed;
      await act(() => queryClient.invalidateQueries({ queryKey: ["graph"] }));
      await waitFor(() => expect(rows()).toHaveLength(listed.length));
    };
    await readAgain([first]);
    // A decision taken back, or a classification that returned to the source.
    await readAgain([first, third]);
    expect(tick(TO_C, FROM_C)).not.toBeChecked();
    expect(tick(TO_A, FROM_A)).toBeChecked();
    expect(bar()).toHaveTextContent("1 selected");
  });

  test.each([
    ["marked", "They do not need it…", "The selected results do not need the classification", "Save"],
    ["decided", "Mark the results too", "Mark the selected results", "Mark the results too"],
  ])("rows that leave under an open dialog (%s) cannot be confirmed, and closing it keeps the keyboard", async (_how, opener, title, confirm) => {
    const user = userEvent.setup();
    const backend = server([first, third]);
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const fetchMock = setup(backend);
    renderPage("/results-to-check", { portals: true, queryClient });
    await table();
    // Ticked from the header: no row has had the keyboard, so nothing but the closing can say where it goes.
    await user.click(tickPage());
    await user.click(screen.getByRole("button", { name: opener }));
    const dialog = await screen.findByRole("dialog", { name: title });
    backend.state.toCheck = [fourth];
    await act(() => queryClient.invalidateQueries({ queryKey: ["graph"] }));
    await waitFor(() => expect(dialog).toHaveTextContent("(rows: 0)"));
    expect(within(dialog).getByRole("button", { name: confirm })).toBeDisabled();
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    await waitFor(() => expect(resultLink(0)).toHaveFocus());
    expect(sent(fetchMock, "POST")).toEqual([]);
  });

  test("a bar that goes from under the keyboard leaves it on the list", async () => {
    const user = userEvent.setup();
    const backend = server();
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    setup(backend);
    renderPage("/results-to-check", { queryClient });
    await table();
    // Ticked from the header: no row has had the keyboard, so only the bar says that it had it.
    await user.click(tickPage());
    act(() => screen.getByRole("button", { name: "Clear selection" }).focus());
    backend.state.toCheck = [fourth];
    await act(() => queryClient.invalidateQueries({ queryKey: ["graph"] }));
    await waitFor(() => expect(bar()).not.toBeInTheDocument());
    await waitFor(() => expect(list()).toHaveFocus());
  });

  test.each([
    ["by its own button", 404],
    ["through its dialog", 409],
  ])("a single decision refused %s unticks the row that leaves with it", async (how, status) => {
    const user = userEvent.setup();
    const backend = server();
    const gone = () => {
      backend.state.toCheck = [third];
      return jsonResponse(status, { title: "no" });
    };
    setup(backend, [
      { method: "POST", match: "/api/v1/assets/metadata", respond: gone },
      { method: "POST", match: "/api/v1/lineage/exemptions", respond: gone },
    ]);
    renderPage("/results-to-check", { portals: true });
    await table();
    await user.click(tickPage());
    expect(bar()).toHaveTextContent("2 selected");
    if (how === "by its own button") {
      await user.click(markButton(TO_A, FROM_A));
    } else {
      await user.click(lacksButton(TO_A, FROM_A));
      const dialog = await screen.findByRole("dialog");
      await user.click(within(dialog).getByRole("button", { name: "Save" }));
      await within(dialog).findByRole("alert");
      await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    }
    await waitFor(() => expect(rows()).toHaveLength(1));
    expect(bar()).toHaveTextContent("1 selected");
  });

  test("marking sends one request for each classification with each result once, then reads the list once", async () => {
    const user = userEvent.setup();
    const answer = held();
    const backend = server([first, second, third, firstAsPci, fourth]);
    const fetchMock = setup(backend, [
      {
        method: "POST",
        match: "/api/v1/assets/metadata",
        respond: (url, init) =>
          String(init?.body).includes("[2]") ? answer.promise.then(() => backend.mark(url, init)) : backend.mark(url, init),
      },
    ]);
    renderPage("/results-to-check", { portals: true });
    await table();
    await user.click(tick(TO_A, FROM_A));
    await user.click(tick(TO_A, FROM_B));
    await user.click(tick(TO_C, FROM_C));
    await user.click(tick(TO_A, FROM_A, "PCI"));
    const reads = listCalls(fetchMock).length;
    const dialog = await askToMark(user);
    expect(dialog).toHaveTextContent("(rows: 4)");
    expect(sent(fetchMock, "POST")).toEqual([]);
    await user.click(within(dialog).getByRole("button", { name: "Mark the results too" }));
    await waitFor(() => expect(sent(fetchMock, "POST")).toHaveLength(2));
    // Nothing is read, and no row is answered on its own, while the run is going.
    expect(listCalls(fetchMock)).toHaveLength(reads);
    for (const button of screen.getAllByRole("button", { name: /^(Mark it too|Does not need it…):/, hidden: true })) {
      expect(button).toBeDisabled();
    }
    for (const box of screen.getAllByRole("checkbox", { hidden: true })) expect(box).toBeDisabled();
    expect(within(dialog).getByRole("button", { name: "Cancel" })).toBeDisabled();
    fireEvent.keyDown(dialog, { key: "Escape" });
    expect(screen.getByRole("dialog")).toBeInTheDocument();
    await act(async () => answer.release(200));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(sent(fetchMock, "POST")).toEqual([
      ["/api/v1/assets/metadata", { assetIds: [31, 32], addClassificationIds: [1] }],
      ["/api/v1/assets/metadata", { assetIds: [31], addClassificationIds: [2] }],
    ]);
    expect(listCalls(fetchMock)).toHaveLength(reads + 1);
    // Three classifications put on two columns: the answers count, and do not say which columns changed.
    expect(showSuccessToast).toHaveBeenCalledExactlyOnceWith("Classifications added to results: 3");
    expect(rows()).toHaveLength(1);
    expect(bar()).not.toBeInTheDocument();
    await waitFor(() => expect(resultLink(0)).toHaveFocus());
    expect(resultLink(0)).toHaveTextContent(TO_D);
  });

  test("a row marked by its own button takes the other rows of its result out of the selection", async () => {
    const user = userEvent.setup();
    setup(server([first, second, third]));
    renderPage();
    await table();
    await user.click(tickPage());
    expect(bar()).toHaveTextContent("3 selected");
    await user.click(markButton(TO_A, FROM_B));
    await waitFor(() => expect(rows()).toHaveLength(1));
    expect(bar()).toHaveTextContent("1 selected");
    expect(tickPage()).toBeChecked();
  });

  test("while a row is answered on its own, several are not", async () => {
    const user = userEvent.setup();
    const answer = held();
    setup(server(), [{ method: "POST", match: "/api/v1/assets/metadata", respond: () => answer.promise }]);
    renderPage();
    await table();
    await user.click(tick(TO_C, FROM_C));
    await user.click(markButton(TO_A, FROM_A));
    expect(markAll()).toBeDisabled();
    await act(async () => answer.release(500));
    await waitFor(() => expect(markAll()).toBeEnabled());
  });

  test.each([404, 400])("a %i keeps what was not marked selected, says why once and does not offer to ask again", async (status) => {
    const user = userEvent.setup();
    const backend = server([first, third, firstAsPci]);
    const answer = held();
    const fetchMock = setup(backend, [
      {
        method: "POST",
        match: "/api/v1/assets/metadata",
        respond: (url, init) => (String(init?.body).includes("[2]") ? answer.promise : backend.mark(url, init)),
      },
    ]);
    renderPage("/results-to-check", { portals: true });
    await table();
    await user.click(tickPage());
    const reads = listCalls(fetchMock).length;
    const dialog = await askToMark(user);
    await user.click(within(dialog).getByRole("button", { name: "Mark the results too" }));
    await waitFor(() => expect(sent(fetchMock, "POST")).toHaveLength(2));
    await loseTheKeyboard();
    await act(async () => answer.release(status));
    expect(await within(dialog).findByRole("alert")).toHaveTextContent(
      "Nothing was marked as PCI: a result is no longer in the catalog, the classification is gone, or a result already has 50",
    );
    expect(screen.getAllByRole("alert", { hidden: true })).toHaveLength(1);
    expect(within(dialog).getByRole("button", { name: "Mark the results too" })).toBeDisabled();
    expect(within(dialog).getByRole("button", { name: "Cancel" })).toHaveFocus();
    expect(listCalls(fetchMock)).toHaveLength(reads + 1);
    expect(showSuccessToast).toHaveBeenCalledExactlyOnceWith("Classifications added to results: 2");
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(bar()).toHaveTextContent("1 selected");
    expect(tick(TO_A, FROM_A, "PCI")).toBeChecked();
    await waitFor(() => expect(markAll()).toHaveFocus());
  });

  test.each([
    ["500", () => jsonResponse(500, { title: "no" }), "Save failed (500) The rows that were not marked are still selected."],
    ["429", () => jsonResponse(429, { title: "no" }), "Save failed (429) The rows that were not marked are still selected."],
    [
      "request without an answer",
      () => Promise.reject(new TypeError("Failed to fetch")),
      "No answer came, so it is not known whether the last change was saved. The rows that were not marked",
    ],
  ])("after a %s it can be tried again, and only what is still selected is sent", async (_name, failed, said) => {
    const user = userEvent.setup();
    const backend = server([first, third, firstAsPci]);
    let failing = true;
    const fetchMock = setup(backend, [
      {
        method: "POST",
        match: "/api/v1/assets/metadata",
        respond: (url, init) => (failing && String(init?.body).includes("[2]") ? failed() : backend.mark(url, init)),
      },
    ]);
    renderPage("/results-to-check", { portals: true });
    await table();
    await user.click(tickPage());
    const reads = listCalls(fetchMock).length;
    const dialog = await askToMark(user);
    const confirm = within(dialog).getByRole("button", { name: "Mark the results too" });
    await user.click(confirm);
    expect(await within(dialog).findByRole("alert")).toHaveTextContent(said);
    expect(within(dialog).getByRole("alert")).not.toHaveTextContent("Check your connection");
    expect(listCalls(fetchMock)).toHaveLength(reads + 1);
    expect(dialog).toHaveTextContent("(rows: 1)");
    failing = false;
    await user.click(confirm);
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(sent(fetchMock, "POST").at(-1)).toEqual(["/api/v1/assets/metadata", { assetIds: [31], addClassificationIds: [2] }]);
    expect(sent(fetchMock, "POST")).toHaveLength(3);
    expect(await screen.findByText("Nothing to check")).toBeInTheDocument();
    await waitFor(() => expect(list()).toHaveFocus());
  });

  test("cancelling before anything is sent keeps the selection and gives the keyboard back", async () => {
    const user = userEvent.setup();
    const fetchMock = setup();
    renderPage("/results-to-check", { portals: true });
    await table();
    await user.click(tickPage());
    const dialog = await askToMark(user);
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(bar()).toHaveTextContent("2 selected");
    await waitFor(() => expect(markAll()).toHaveFocus());
    expect(sent(fetchMock, "POST")).toEqual([]);
  });
});

describe("Results to check, several results that do not need it", () => {
  const bar = () => screen.queryByRole("region", { name: "Bulk actions" });
  const tickPage = () => screen.getByRole("checkbox", { name: "Select all rows on this page" });
  const lackAll = () => screen.getByRole("button", { name: "They do not need it…" });
  const askWhy = async (user: ReturnType<typeof userEvent.setup>) => {
    await user.click(lackAll());
    return screen.findByRole("dialog", { name: "The selected results do not need the classification" });
  };
  const reasonOf = (dialog: HTMLElement) => within(dialog).getByRole("textbox", { name: "Why (optional)" });
  const save = (dialog: HTMLElement) => within(dialog).getByRole("button", { name: "Save" });
  /** A server that answers the decision about the result of [third] with [status]. */
  const refusing = (backend: Server, status: () => number | null): MockRoute => ({
    method: "POST",
    match: "/api/v1/lineage/exemptions",
    respond: (url, init) => {
      const answer = String(init?.body).includes('"toId":32') ? status() : null;
      return answer === null ? backend.exemptIt(url, init) : jsonResponse(answer, { title: "no" });
    },
  });
  const decisions = (fetchMock: Setup) => sent(fetchMock, "POST").map(([, body]) => body);
  const about = (fromId: number, toId: number, note: string | null) => ({ fromId, toId, classificationId: 1, note });

  test.each([
    ["  A yes or no.  ", "A yes or no."],
    ["   ", null],
  ])("one request for each row in the order of the list, with the reason %j trimmed, and one read after them", async (typed, note) => {
    const user = userEvent.setup();
    const answer = held();
    const backend = server([first, third, fourth]);
    const fetchMock = setup(backend, [
      {
        method: "POST",
        match: "/api/v1/lineage/exemptions",
        respond: (url, init) =>
          String(init?.body).includes('"toId":32') ? answer.promise.then(() => backend.exemptIt(url, init)) : backend.exemptIt(url, init),
      },
    ]);
    renderPage("/results-to-check", { portals: true });
    await table();
    // Ticked from the bottom up: what is sent follows the list, not the ticking.
    for (const box of screen.getAllByRole("checkbox", { name: /^Select shop/ }).reverse()) await user.click(box);
    const reads = listCalls(fetchMock).length;
    const dialog = await askWhy(user);
    expect(dialog).toHaveTextContent("(rows: 3)");
    await user.type(reasonOf(dialog), typed);
    await user.click(save(dialog));
    await waitFor(() => expect(decisions(fetchMock)).toHaveLength(2));
    expect(within(dialog).getByText("1 of 3")).toHaveAttribute("aria-live", "polite");
    expect(listCalls(fetchMock)).toHaveLength(reads);
    expect(within(dialog).getByRole("button", { name: "Cancel" })).toBeDisabled();
    fireEvent.keyDown(dialog, { key: "Escape" });
    expect(screen.getByRole("dialog")).toBeInTheDocument();
    // A second press while the run is going starts nothing.
    fireEvent.submit(reasonOf(dialog).closest("form")!);
    expect(screen.getByRole("button", { name: markName(TO_D, "shop.public.orders.fax"), hidden: true })).toBeDisabled();
    await act(async () => answer.release(200));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(decisions(fetchMock)).toEqual([about(11, 31, note), about(12, 32, note), about(13, 33, note)]);
    expect(listCalls(fetchMock)).toHaveLength(reads + 1);
    expect(showSuccessToast).toHaveBeenCalledExactlyOnceWith("Taken off the results to check: 3");
    expect(screen.queryByText(/^Left as they are/)).not.toBeInTheDocument();
    expect(await screen.findByText("Nothing to check")).toBeInTheDocument();
    expect(bar()).not.toBeInTheDocument();
    await waitFor(() => expect(list()).toHaveFocus());
  });

  test.each([409, 404])("a row with nothing left to decide (%i) is counted and said, and the run goes on", async (status) => {
    const user = userEvent.setup();
    const backend = server([first, third, fourth]);
    const fetchMock = setup(backend, [
      refusing(backend, () => {
        backend.state.toCheck = backend.state.toCheck.filter((row) => row !== third);
        return status;
      }),
    ]);
    renderPage("/results-to-check", { portals: true });
    await table();
    await user.click(tickPage());
    const dialog = await askWhy(user);
    await user.click(save(dialog));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(decisions(fetchMock)).toHaveLength(3);
    expect(showSuccessToast).toHaveBeenCalledExactlyOnceWith("Taken off the results to check: 2");
    const said = screen.getByRole("note");
    expect(said).toHaveTextContent("Left as they are: 1. They were no longer to check, or somebody had decided already.");
    expect(said.closest('[role="status"]')).not.toBeNull();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(bar()).not.toBeInTheDocument();
    await user.click(within(said).getByRole("button", { name: "Dismiss this note" }));
    expect(screen.queryByRole("note")).not.toBeInTheDocument();
    await waitFor(() => expect(list()).toHaveFocus());
  });

  test("a busy database is no answer about the row: the run stops and the row stays selected", async () => {
    const user = userEvent.setup();
    const backend = server([first, third, fourth]);
    const fetchMock = setup(backend, [
      {
        method: "POST",
        match: "/api/v1/lineage/exemptions",
        respond: (url, init) =>
          String(init?.body).includes('"toId":32')
            ? jsonResponse(409, { type: "urn:hypatia:database-busy", status: 409, databases: ["billing"] })
            : backend.exemptIt(url, init),
      },
    ]);
    renderPage("/results-to-check", { portals: true });
    await table();
    await user.click(tickPage());
    const dialog = await askWhy(user);
    await user.click(save(dialog));
    expect(await within(dialog).findByRole("alert")).toHaveTextContent(
      "The database “billing” is being imported or changed, so this request changed nothing. Try again shortly.",
    );
    expect(screen.queryByText(/^Left as they are/)).not.toBeInTheDocument();
    expect(decisions(fetchMock).length).toBeLessThan(3);
    expect(save(dialog)).toBeEnabled();
  });

  test("a failure stops the run, says how far it got and leaves the rest selected", async () => {
    const user = userEvent.setup();
    const backend = server([first, third, fourth]);
    let failing = true;
    const fetchMock = setup(backend, [refusing(backend, () => (failing ? 500 : null))]);
    renderPage("/results-to-check", { portals: true });
    await table();
    await user.click(tickPage());
    const reads = listCalls(fetchMock).length;
    const dialog = await askWhy(user);
    await user.type(reasonOf(dialog), "A number.");
    await user.click(save(dialog));
    expect(await within(dialog).findByRole("alert")).toHaveTextContent(
      "Save failed (500) Stopped after 1 of 3. The rest is still selected.",
    );
    expect(screen.getAllByRole("alert", { hidden: true })).toHaveLength(1);
    expect(decisions(fetchMock)).toHaveLength(2);
    expect(listCalls(fetchMock)).toHaveLength(reads + 1);
    expect(showSuccessToast).toHaveBeenCalledExactlyOnceWith("Taken off the results to check: 1");
    expect(dialog).toHaveTextContent("(rows: 2)");
    failing = false;
    await user.click(save(dialog));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(decisions(fetchMock).slice(2)).toEqual([about(12, 32, "A number."), about(13, 33, "A number.")]);
    expect(await screen.findByText("Nothing to check")).toBeInTheDocument();
    await waitFor(() => expect(list()).toHaveFocus());
  });

  test("a request without an answer claims nothing about what it saved", async () => {
    const user = userEvent.setup();
    const backend = server([first, third]);
    const fetchMock = setup(backend, [
      {
        method: "POST",
        match: "/api/v1/lineage/exemptions",
        // Saved, and the answer lost on the way.
        respond: (url, init) => {
          backend.exemptIt(url, init);
          return Promise.reject(new TypeError("Failed to fetch"));
        },
      },
    ]);
    renderPage("/results-to-check", { portals: true });
    await table();
    await user.click(tickPage());
    const reads = listCalls(fetchMock).length;
    const dialog = await askWhy(user);
    await user.click(save(dialog));
    expect(await within(dialog).findByRole("alert")).toHaveTextContent(
      "No answer came, so it is not known whether the last change was saved. Stopped after 0 of 2.",
    );
    expect(listCalls(fetchMock)).toHaveLength(reads + 1);
    // What the list shows no longer is not selected any more.
    expect(dialog).toHaveTextContent("(rows: 1)");
  });

  test("where every row left with the failure, the keyboard goes to what can still be pressed", async () => {
    const user = userEvent.setup();
    const backend = server();
    const answer = held();
    setup(backend, [{ method: "POST", match: "/api/v1/lineage/exemptions", respond: () => answer.promise }]);
    renderPage("/results-to-check", { portals: true });
    await table();
    await user.click(screen.getByRole("checkbox", { name: `Select ${TO_A}, made from ${FROM_A}, for GDPR` }));
    const dialog = await askWhy(user);
    await user.click(save(dialog));
    await loseTheKeyboard();
    backend.state.toCheck = [third];
    await act(async () => answer.release(500));
    await waitFor(() => expect(dialog).toHaveTextContent("(rows: 0)"));
    expect(save(dialog)).toBeDisabled();
    await waitFor(() => expect(within(dialog).getByRole("button", { name: "Cancel" })).toHaveFocus());
  });

  test("a reason that cannot be saved stays in the dialog, and closing it keeps the selection", async () => {
    const user = userEvent.setup();
    const answer = held();
    const fetchMock = setup(server(), [{ method: "POST", match: "/api/v1/lineage/exemptions", respond: () => answer.promise }]);
    renderPage("/results-to-check", { portals: true });
    await table();
    await user.click(tickPage());
    const dialog = await askWhy(user);
    await user.type(reasonOf(dialog), "Odd.");
    await user.click(save(dialog));
    await loseTheKeyboard();
    await act(async () => answer.release(400));
    expect(await within(dialog).findByRole("alert")).toHaveTextContent(
      "Either the classification no longer exists, or the reason holds characters that cannot be saved. Stopped after 0 of 2.",
    );
    expect(reasonOf(dialog)).toHaveValue("Odd.");
    await waitFor(() => expect(save(dialog)).toHaveFocus());
    expect(decisions(fetchMock)).toHaveLength(1);
    expect(showSuccessToast).not.toHaveBeenCalled();
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(bar()).toHaveTextContent("2 selected");
    await waitFor(() => expect(lackAll()).toHaveFocus());
    // Opened again it starts empty.
    const again = await askWhy(user);
    expect(reasonOf(again)).toHaveValue("");
    expect(within(again).queryByRole("alert")).not.toBeInTheDocument();
  });

  test("a decision saved by a row's own dialog takes that row out of the selection", async () => {
    const user = userEvent.setup();
    setup();
    renderPage("/results-to-check", { portals: true });
    await table();
    await user.click(tickPage());
    await user.click(lacksButton(TO_A, FROM_A));
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Save" }));
    await waitFor(() => expect(rows()).toHaveLength(1));
    expect(bar()).toHaveTextContent("1 selected");
  });

  test("it does so also where reading the list again fails, so that the row is not marked with the others", async () => {
    const user = userEvent.setup();
    const backend = server();
    let saved = false;
    const exemptIt = (url: string, init?: RequestInit) => {
      saved = true;
      return backend.exemptIt(url, init);
    };
    setup(backend, [
      { match: "/api/v1/lineage/checks", respond: (url: string) => (saved ? jsonResponse(500, {}) : backend.list(url)) },
      { method: "POST", match: "/api/v1/lineage/exemptions", respond: exemptIt },
    ]);
    renderPage("/results-to-check", { portals: true });
    await table();
    await user.click(tickPage());
    await user.click(lacksButton(TO_A, FROM_A));
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Save" }));
    await waitFor(() => expect(bar()).toHaveTextContent("1 selected"));
    expect(rows()).toHaveLength(2);
  });

  test("a run stops when the person who confirmed it has signed out, and says nothing to the next one", async () => {
    const user = userEvent.setup();
    const answer = held();
    const fetchMock = setup(server(), [{ method: "POST", match: "/api/v1/lineage/exemptions", respond: () => answer.promise }]);
    renderPage("/results-to-check", { portals: true });
    await table();
    await user.click(tickPage());
    const dialog = await askWhy(user);
    await user.click(save(dialog));
    await waitFor(() => expect(decisions(fetchMock)).toHaveLength(1));
    clearSession();
    await act(async () => answer.release(201));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(decisions(fetchMock)).toHaveLength(1);
    expect(showSuccessToast).not.toHaveBeenCalled();
  });
});

describe("Results to check, a run that the page is left during", () => {
  const tickPage = () => screen.getByRole("checkbox", { name: "Select all rows on this page" });
  const awayTitle = "The run you left did not go through in full";

  function renderRoutes() {
    const { router } = renderWithRouter(
      [
        { path: "/results-to-check", element: <ResultsToCheck /> },
        { path: "/elsewhere", element: <p>Elsewhere</p> },
      ],
      { entries: ["/results-to-check"] },
    );
    return {
      leave: () => act(() => router.navigate("/elsewhere")),
      back: () => act(() => router.navigate("/results-to-check")),
    };
  }

  /** Ticks all and confirms a mark whose answer is [answer]'s; the page is left while it is awaited. */
  async function markAndLeave(user: ReturnType<typeof userEvent.setup>) {
    const page = renderRoutes();
    await table();
    await user.click(tickPage());
    await user.click(screen.getByRole("button", { name: "Mark the results too" }));
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Mark the results too" }));
    await page.leave();
    return page;
  }

  test("the page opened again waits for it, and then says inline how it ended, once", async () => {
    const user = userEvent.setup();
    const answer = held();
    const fetchMock = setup(server(), [{ method: "POST", match: "/api/v1/assets/metadata", respond: () => answer.promise }]);
    const { leave, back } = await markAndLeave(user);
    await back();
    await table();
    expect(tickPage()).toBeDisabled();
    expect(markButton(TO_A, FROM_A)).toBeDisabled();
    expect(lacksButton(TO_C, FROM_C)).toBeDisabled();
    expect(screen.queryByText(awayTitle)).not.toBeInTheDocument();
    await act(async () => answer.release(500));
    const said = await screen.findByRole("alert");
    expect(said).toHaveTextContent(awayTitle);
    expect(said).toHaveTextContent("Save failed (500) The list shows what is still to check.");
    expect(tickPage()).toBeEnabled();
    expect(sent(fetchMock, "POST")).toHaveLength(1);
    // Errors stay inline: nothing is said of this by a toast.
    expect(showSuccessToast).not.toHaveBeenCalled();
    // It stays for the next opening until it has been dismissed.
    await leave();
    await back();
    await user.click(within(await screen.findByRole("alert")).getByRole("button", { name: "Dismiss this note" }));
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    await waitFor(() => expect(list()).toHaveFocus());
    await leave();
    await back();
    await table();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("decisions that stopped with nobody there say how far they got and what they passed over", async () => {
    const user = userEvent.setup();
    const answer = held();
    const backend = server([first, third, fourth]);
    setup(backend, [
      {
        method: "POST",
        match: "/api/v1/lineage/exemptions",
        respond: (url, init) => {
          const body = String(init?.body);
          if (body.includes('"toId":31')) return jsonResponse(409, { title: "no" });
          return body.includes('"toId":33') ? answer.promise : backend.exemptIt(url, init);
        },
      },
    ]);
    const { leave, back } = renderRoutes();
    await table();
    await user.click(tickPage());
    await user.click(screen.getByRole("button", { name: "They do not need it…" }));
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Save" }));
    await leave();
    await act(async () => answer.release(500));
    await waitFor(() => expect(showSuccessToast).toHaveBeenCalledWith("Taken off the results to check: 1"));
    await back();
    expect(await screen.findByRole("alert")).toHaveTextContent(
      "Save failed (500) Stopped after 2 of 3. The list shows what is still to check. Left as they are: 1.",
    );
  });

  test("a run that went through with nobody there leaves nothing to say", async () => {
    const user = userEvent.setup();
    const answer = held();
    const backend = server();
    setup(backend, [
      {
        method: "POST",
        match: "/api/v1/assets/metadata",
        respond: (url, init) => answer.promise.then(() => backend.mark(url, init)),
      },
    ]);
    const { back } = await markAndLeave(user);
    await act(async () => answer.release(200));
    await waitFor(() => expect(showSuccessToast).toHaveBeenCalledWith("Classifications added to results: 2"));
    await back();
    expect(await screen.findByText("Nothing to check")).toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("what the dialog has said is not said again", async () => {
    const user = userEvent.setup();
    setup(server(), [{ method: "POST", match: "/api/v1/assets/metadata", respond: () => jsonResponse(500, { title: "no" }) }]);
    const { leave, back } = renderRoutes();
    await table();
    await user.click(tickPage());
    await user.click(screen.getByRole("button", { name: "Mark the results too" }));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Mark the results too" }));
    await within(dialog).findByRole("alert");
    await leave();
    await back();
    await table();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });
});
