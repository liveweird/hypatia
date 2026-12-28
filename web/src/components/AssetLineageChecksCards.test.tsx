import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { act, screen, waitFor, within } from "@testing-library/react";
import { QueryClient } from "@tanstack/react-query";
import AssetLineageChecksCards from "./AssetLineageChecksCards";
import type { LineageCheck, LineageCheckRole } from "../api/lineageChecks";
import { column, ref } from "../test/assetFixtures";
import { classificationRef } from "../test/databaseFixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { renderWithProviders } from "../test/render";
import { showSuccessToast } from "../utils/toast";

vi.mock("../utils/toast", () => ({ showSuccessToast: vi.fn() }));

const gdpr = classificationRef();
const TO = "billing.public.totals.contact";
const source = (id: number, path: string) => ref({ id, name: path.split(".").at(-1)!, path, tableId: 1 });
const check = (fromId: number, from: string, extra: Partial<LineageCheck> = {}): LineageCheck => ({
  classification: gdpr,
  from: source(fromId, from),
  to: ref({ id: 20, name: "contact", path: TO, tableId: 10 }),
  exemptionId: null,
  note: null,
  exemptedAt: null,
  exemptedByName: null,
  silentBecause: null,
  ...extra,
});
const A = "billing.public.orders.email";
const B = "billing.public.users.email";
const C = "billing.public.orders.phone";
const first = check(11, A);
const second = check(21, B);
const decision = { exemptionId: 7, note: "Only yes or no.", exemptedAt: 1_700_000_000_000, exemptedByName: "Alice" };
const decided = check(12, C, decision);
const silent = check(12, C, { ...decision, silentBecause: "RESULT_MARKED" });

/** The server: the rows of the column, and the three decisions, which change them. */
function server(initial: LineageCheck[], truncated = false) {
  const state = { items: initial };
  const list = () => jsonResponse(200, { items: state.items, truncated });
  const mark = (_url: string, init?: RequestInit) => {
    const { assetIds } = JSON.parse(String(init?.body)) as { assetIds: number[] };
    state.items = state.items.filter((row) => row.exemptionId !== null || !assetIds.includes(row.to.id));
    return jsonResponse(200, { changed: 1, unchanged: 0 });
  };
  const exemptIt = (_url: string, init?: RequestInit) => {
    const { fromId, toId } = JSON.parse(String(init?.body)) as { fromId: number; toId: number };
    state.items = state.items.map((row) => (row.from.id === fromId && row.to.id === toId ? { ...row, ...decision } : row));
    return jsonResponse(201, {});
  };
  const takeBack = () => {
    state.items = state.items.flatMap((row) => {
      if (row.exemptionId === null) return [row];
      if (row.silentBecause !== null) return [];
      return [{ ...row, exemptionId: null, note: null, exemptedAt: null, exemptedByName: null }];
    });
    return new Response(null, { status: 204 });
  };
  return { state, list, mark, exemptIt, takeBack };
}

type Backend = ReturnType<typeof server>;

/** The page of the column, with rows of its own for each end it can be; an end that [cards] does not name has none. */
function render(cards: Partial<Record<LineageCheckRole, Backend>>, extra: MockRoute[] = [], queryClient?: QueryClient) {
  const backends = Object.values(cards);
  const backend = backends[0];
  /** A change is for whichever card has the row. */
  const onAll = (change: (b: Backend) => (url: string, init?: RequestInit) => Response) => (url: string, init?: RequestInit) =>
    backends.map((b) => change(b)(url, init))[0];
  const fetchMock = mockFetch([
    ...extra,
    {
      match: "/api/v1/assets/20/lineage-checks",
      respond: (url) => (cards[new URL(url, "http://localhost").searchParams.get("as") as LineageCheckRole] ?? server([])).list(),
    },
    { method: "POST", match: "/api/v1/assets/metadata", respond: onAll((b) => b.mark) },
    { method: "POST", match: "/api/v1/lineage/exemptions", respond: onAll((b) => b.exemptIt) },
    { method: "DELETE", match: "/api/v1/lineage/exemptions/7", respond: backend.takeBack },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  renderWithProviders(
    <main id="main-content" tabIndex={-1}>
      <AssetLineageChecksCards column={column()} />
    </main>,
    { portals: true, queryClient },
  );
  return fetchMock;
}

const setup = (backend: Backend, extra: MockRoute[] = [], queryClient?: QueryClient) => render({ RESULT: backend }, extra, queryClient);

type Setup = ReturnType<typeof render>;
const reads = (fetchMock: Setup, role: LineageCheckRole = "RESULT") =>
  fetchMock.mock.calls.filter(([url]) => String(url) === `/api/v1/assets/20/lineage-checks?as=${role}`).length;
const sent = (fetchMock: Setup, method: string) =>
  fetchMock.mock.calls.filter(([, init]) => init?.method === method).map(([url, init]) => [String(url), init?.body ? JSON.parse(String(init.body)) : null]);

const card = (name = "Result to check") => screen.findByRole("group", { name });
const table = (name: string) => screen.getByRole("table", { name });
const headers = (name: string) =>
  within(table(name))
    .getAllByRole("columnheader")
    .map((th) => th.textContent);
const named = (from: string) => `${TO}, GDPR, made from ${from}`;
const markButton = (from: string) => screen.getByRole("button", { name: `Mark it too: ${TO} as GDPR, made from ${from}` });
const lacksButton = (from: string) => screen.getByRole("button", { name: `Does not need it…: ${named(from)}` });

describe("What a column is to check for, on its page", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
    vi.mocked(showSuccessToast).mockClear();
  });
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  test("there is no card while there is nothing to say", async () => {
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    setup(server([]), [], queryClient);
    await waitFor(() => expect(queryClient.getQueryState(["assets", "lineageChecks", 20, "RESULT"])?.status).toBe("success"));
    expect(screen.queryByRole("group")).not.toBeInTheDocument();
    expect(screen.queryByRole("heading")).not.toBeInTheDocument();
  });

  test("what is to check, what was decided and what no longer applies each have a table of their own", async () => {
    setup(server([first, decided, check(31, "billing.public.old.email", { ...decision, silentBecause: "NO_FLOW" })]));
    await card();
    expect(screen.getByText(/what is to check, and what somebody has decided/)).toBeInTheDocument();
    expect(headers("To check")).toEqual(["Classification", "Made from", "Operations"]);
    expect(headers("Decided")).toEqual(["Classification", "Made from", "Decision", "Operations"]);
    expect(headers("No longer applies")).toEqual(["Classification", "Made from", "Decision", "Operations"]);
    // The result is the page's own column: a row links only to its source.
    const links = within(table("To check")).getAllByRole("link");
    expect(links.map((link) => link.getAttribute("href")).filter((href) => href!.startsWith("/assets/"))).toEqual(["/assets/11"]);
    expect(links[0]).toHaveTextContent(A);
    expect(within(table("Decided")).getByText(/Only yes or no\./)).toBeInTheDocument();
    expect(within(table("No longer applies")).getByText(/no longer made from this source/)).toBeInTheDocument();
    expect(screen.queryByText(/of them are shown/)).not.toBeInTheDocument();
  });

  test("with only decisions the card is named after them, and says when there are more rows", async () => {
    setup(server([decided], true));
    await card("Decisions about this result");
    expect(screen.queryByRole("table", { name: "To check" })).not.toBeInTheDocument();
    expect(screen.getByText("Only 200 of them are shown. The page “Results to check” has all of them.")).toBeInTheDocument();
  });

  test("an answer that failed is said, and is not taken for nothing to check", async () => {
    setup(server([]), [{ match: /\/assets\/20\/lineage-checks\?as=RESULT$/, respond: { status: 500, body: { title: "no" } } }]);
    expect(await screen.findByText("The list could not be loaded")).toBeInTheDocument();
    expect(screen.queryByText("Decisions about this result")).not.toBeInTheDocument();
  });

  test("a mark is sent for this column, said, and both this card and the list are read again", async () => {
    const user = userEvent.setup();
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    queryClient.setQueryData(["graph", "lineageChecks", {}, 1, 20], { items: [], total: 0 });
    const fetchMock = setup(server([first, decided]), [], queryClient);
    await card();
    await user.click(markButton(A));
    await card("Decisions about this result");
    expect(sent(fetchMock, "POST")).toEqual([["/api/v1/assets/metadata", { assetIds: [20], addClassificationIds: [1] }]]);
    expect(showSuccessToast).toHaveBeenCalledWith("Result marked");
    expect(reads(fetchMock)).toBe(2);
    expect(queryClient.getQueryState(["graph", "lineageChecks", {}, 1, 20])?.isInvalidated).toBe(true);
  });

  test("the keyboard goes to the card as a row leaves", async () => {
    const user = userEvent.setup();
    setup(server([first, decided]));
    await card();
    expect(document.body).toHaveFocus();
    await user.click(markButton(A));
    await waitFor(() => expect(screen.getByRole("group", { name: "Decisions about this result" })).toHaveFocus());
  });

  test("the card leaves with its last row, and the keyboard goes to the page", async () => {
    const user = userEvent.setup();
    setup(server([first]));
    await card();
    await user.click(markButton(A));
    await waitFor(() => expect(screen.queryByRole("group")).not.toBeInTheDocument());
    expect(screen.getByRole("main")).toHaveFocus();
  });

  test("a dialog closed after its row has left says its refusal once, and gives the card the keyboard", async () => {
    const user = userEvent.setup();
    const backend = server([first, second]);
    setup(backend, [
      {
        method: "POST",
        match: "/api/v1/lineage/exemptions",
        respond: () => {
          backend.state.items = [first];
          return jsonResponse(409, { title: "stale" });
        },
      },
    ]);
    await card();
    await user.click(lacksButton(B));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Save" }));
    expect(await within(dialog).findByRole("alert")).toBeInTheDocument();
    expect(screen.getAllByRole("alert")).toHaveLength(1);
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.getByRole("group", { name: "Result to check" })).toHaveFocus());
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("a refusal that leaves no row is still said in its dialog, and the card stays behind it", async () => {
    const user = userEvent.setup();
    const backend = server([decided]);
    setup(backend, [
      {
        method: "DELETE",
        match: "/api/v1/lineage/exemptions/7",
        respond: () => {
          backend.state.items = [];
          return jsonResponse(404, { title: "gone" });
        },
      },
    ]);
    await card("Decisions about this result");
    await user.click(screen.getByRole("button", { name: /^Take it back: / }));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Take it back" }));
    expect(await within(dialog).findByRole("alert")).toBeInTheDocument();
    await waitFor(() => expect(screen.queryByRole("table")).not.toBeInTheDocument());
    expect(screen.getByRole("dialog")).toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("group")).not.toBeInTheDocument());
    expect(screen.getByRole("main")).toHaveFocus();
  });

  test("clearing the only decision removes the card and gives the page the keyboard", async () => {
    const user = userEvent.setup();
    setup(server([silent]));
    await card("Decisions about this result");
    await user.click(screen.getByRole("button", { name: /^Clear the decision: / }));
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Clear the decision" }));
    await waitFor(() => expect(screen.queryByRole("group")).not.toBeInTheDocument());
    await waitFor(() => expect(showSuccessToast).toHaveBeenCalledWith("Decision cleared"));
    await waitFor(() => expect(screen.getByRole("main")).toHaveFocus());
  });

  test("that the result does not need it is asked about the row's pair, and the row moves under Decided", async () => {
    const user = userEvent.setup();
    const fetchMock = setup(server([first, second]));
    await card();
    await user.click(lacksButton(B));
    const dialog = await screen.findByRole("dialog", { name: `${TO} does not need GDPR` });
    await user.type(within(dialog).getByRole("textbox"), "Yes or no");
    await user.click(within(dialog).getByRole("button", { name: "Save" }));
    await waitFor(() => expect(screen.getByRole("table", { name: "Decided" })).toBeInTheDocument());
    expect(sent(fetchMock, "POST")).toEqual([
      ["/api/v1/lineage/exemptions", { fromId: 21, toId: 20, classificationId: 1, note: "Yes or no" }],
    ]);
    expect(showSuccessToast).toHaveBeenCalledWith("Taken off the results to check");
    await waitFor(() => expect(screen.getByRole("group", { name: "Result to check" })).toHaveFocus());
  });

  test.each([
    [decided, "Take it back", "Take the decision back?", /will be listed again/, "Back among the results to check", ""],
    [
      silent,
      "Clear the decision",
      "Clear the decision?",
      /no longer applies, so the results to check stay/,
      "Decision cleared",
      "?onlySilent=true",
    ],
  ])("a decision is undone in words of its own (%#)", async (row, button, title, body, toast, query) => {
    const user = userEvent.setup();
    const fetchMock = setup(server([first, row]));
    await card();
    await user.click(screen.getByRole("button", { name: new RegExp(`^${button}: `) }));
    const dialog = await screen.findByRole("dialog", { name: title });
    expect(within(dialog).getByText(body)).toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: button }));
    await waitFor(() => expect(showSuccessToast).toHaveBeenCalledWith(toast));
    expect(sent(fetchMock, "DELETE")).toEqual([[`/api/v1/lineage/exemptions/7${query}`, null]]);
    await waitFor(() => expect(screen.getByRole("group", { name: "Result to check" })).toHaveFocus());
  });

  test("a decision that applies again is kept: it is said why, not offered again, and the card is read again", async () => {
    const user = userEvent.setup();
    const backend = server([silent]);
    const fetchMock = setup(backend, [
      {
        method: "DELETE",
        match: "/api/v1/lineage/exemptions/7",
        respond: () => {
          backend.state.items = [decided];
          return jsonResponse(409, { status: 409, type: "urn:hypatia:lineage-decision-applies", detail: "secret words" });
        },
      },
    ]);
    await card("Decisions about this result");
    await user.click(screen.getByRole("button", { name: /^Clear the decision: / }));
    const dialog = await screen.findByRole("dialog", { name: "Clear the decision?" });
    const before = reads(fetchMock);
    await user.click(within(dialog).getByRole("button", { name: "Clear the decision" }));
    const alert = await within(dialog).findByRole("alert");
    expect(alert).toHaveTextContent("The decision could not be cleared");
    expect(alert).toHaveTextContent("The decision applies again, so it was kept. To remove it all the same, take it back in the list “Decided”.");
    expect(dialog).not.toHaveTextContent("secret");
    expect(within(dialog).getByRole("button", { name: "Clear the decision" })).toBeDisabled();
    // The row is under Decided now, and the dialog still speaks of what it was opened for.
    await waitFor(() => expect(screen.getByRole("table", { name: "Decided", hidden: true })).toBeInTheDocument());
    expect(screen.queryByRole("table", { name: "No longer applies", hidden: true })).not.toBeInTheDocument();
    expect(reads(fetchMock)).toBeGreaterThan(before);
    expect(screen.getByRole("dialog", { name: "Clear the decision?" })).toBeInTheDocument();
    expect(dialog).toHaveTextContent(/no longer applies, so the results to check stay/);
    expect(sent(fetchMock, "DELETE")).toEqual([["/api/v1/lineage/exemptions/7?onlySilent=true", null]]);
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.getByRole("group", { name: "Decisions about this result" })).toHaveFocus());
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(showSuccessToast).not.toHaveBeenCalled();
  });

  test("a refusal is said in its row", async () => {
    const user = userEvent.setup();
    setup(server([first, second]), [{ method: "POST", match: "/api/v1/assets/metadata", respond: { status: 500, body: { title: "no" } } }]);
    await card();
    await user.click(markButton(B));
    const row = within(table("To check")).getAllByRole("row")[2];
    expect(await within(row).findByRole("alert")).toBeInTheDocument();
    expect(within(table("To check")).getAllByRole("alert")).toHaveLength(1);
    await user.click(within(row).getByRole("button", { name: "Dismiss this note" }));
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(screen.getByRole("group", { name: "Result to check" })).toHaveFocus();
  });

  test("a refusal whose row has left is said above, and keeps the card", async () => {
    const user = userEvent.setup();
    const backend = server([first]);
    setup(backend, [
      {
        method: "POST",
        match: "/api/v1/assets/metadata",
        respond: () => {
          backend.state.items = [];
          return jsonResponse(404, { title: "gone" });
        },
      },
    ]);
    await card();
    await user.click(markButton(A));
    const alert = await screen.findByRole("alert");
    await waitFor(() => expect(screen.queryByRole("table")).not.toBeInTheDocument());
    expect(alert).toHaveTextContent(`Not saved: ${TO}, GDPR, made from ${A}`);
    expect(alert).toHaveTextContent("The result is no longer in the catalog.");
    await user.click(within(alert).getByRole("button", { name: "Dismiss this note" }));
    await waitFor(() => expect(screen.queryByRole("group")).not.toBeInTheDocument());
    expect(screen.getByRole("main")).toHaveFocus();
  });
});

describe("The results to check made from a column, on its page", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
    vi.mocked(showSuccessToast).mockClear();
  });
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  const SOURCE = "billing.public.invoices.email";
  const TOTALS = "billing.public.totals.email";
  // One result is in another database: its path says so.
  const REPORT = "warehouse.reporting.daily.email";
  const made = (toId: number, to: string, extra: Partial<LineageCheck> = {}): LineageCheck => ({
    ...check(20, SOURCE, extra),
    to: ref({ id: toId, name: "email", path: to, tableId: toId + 100 }),
  });
  const totals = made(31, TOTALS);
  const report = made(32, REPORT);
  const settled = made(33, "billing.public.users.contact", decision);
  const outdated = made(34, "billing.public.old.email", { ...decision, silentBecause: "SOURCE_UNMARKED" });

  const TITLE = "Results to check made from this column";
  const DECIDED_TITLE = "Decisions about results made from this column";
  const TO_CHECK = "To check: results made from this column";
  const mark = (to: string) => screen.getByRole("button", { name: `Mark it too: ${to} as GDPR, made from ${SOURCE}` });
  const lacks = (to: string) => screen.getByRole("button", { name: `Does not need it…: ${to}, GDPR, made from ${SOURCE}` });
  const source = (backend: Backend, extra: MockRoute[] = [], queryClient?: QueryClient) =>
    render({ SOURCE: backend }, extra, queryClient);

  test("its rows show the result, in a table of each kind named by the direction", async () => {
    const fetchMock = source(server([totals, report, settled, outdated]));
    await card(TITLE);
    expect(screen.getByText(/Classifications of this column and the results made from it/)).toBeInTheDocument();
    expect(headers(TO_CHECK)).toEqual(["Classification", "Result", "Operations"]);
    expect(headers("Decided: results made from this column")).toEqual(["Classification", "Result", "Decision", "Operations"]);
    expect(headers("No longer applies: results made from this column")).toEqual(["Classification", "Result", "Decision", "Operations"]);
    const links = within(table(TO_CHECK))
      .getAllByRole("link")
      .filter((link) => link.getAttribute("href")!.startsWith("/assets/"));
    expect(links.map((link) => [link.getAttribute("href"), link.textContent])).toEqual([
      ["/assets/31", TOTALS],
      ["/assets/32", REPORT],
    ]);
    expect(screen.queryByRole("link", { name: SOURCE })).not.toBeInTheDocument();
    expect(reads(fetchMock, "SOURCE")).toBe(1);
    expect(screen.queryByText(/of them are shown/)).not.toBeInTheDocument();
  });

  test("a mark goes on the result of the row, and the card and the list are read again", async () => {
    const user = userEvent.setup();
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    queryClient.setQueryData(["graph", "lineageChecks", {}, 1, 20], { items: [], total: 0 });
    const fetchMock = source(server([totals, report]), [], queryClient);
    await card(TITLE);
    await user.click(mark(REPORT));
    await waitFor(() => expect(within(table(TO_CHECK)).getAllByRole("row")).toHaveLength(2));
    expect(sent(fetchMock, "POST")).toEqual([["/api/v1/assets/metadata", { assetIds: [32], addClassificationIds: [1] }]]);
    expect(showSuccessToast).toHaveBeenCalledWith("Result marked");
    expect(reads(fetchMock, "SOURCE")).toBe(2);
    expect(queryClient.getQueryState(["graph", "lineageChecks", {}, 1, 20])?.isInvalidated).toBe(true);
    await waitFor(() => expect(screen.getByRole("group", { name: TITLE })).toHaveFocus());
  });

  test("that a result does not need it is said of that result, and taken back", async () => {
    const user = userEvent.setup();
    const fetchMock = source(server([totals, report]));
    await card(TITLE);
    await user.click(lacks(REPORT));
    const dialog = await screen.findByRole("dialog", { name: `${REPORT} does not need GDPR` });
    await user.click(within(dialog).getByRole("button", { name: "Save" }));
    await waitFor(() => expect(screen.getByRole("table", { name: "Decided: results made from this column" })).toBeInTheDocument());
    expect(sent(fetchMock, "POST")).toEqual([["/api/v1/lineage/exemptions", { fromId: 20, toId: 32, classificationId: 1, note: null }]]);
    await waitFor(() => expect(screen.getByRole("group", { name: TITLE })).toHaveFocus());

    await user.click(screen.getByRole("button", { name: `Take it back: ${REPORT}, GDPR, made from ${SOURCE}` }));
    const confirm = await screen.findByRole("dialog", { name: "Take the decision back?" });
    expect(within(confirm).getByText(new RegExp(`${REPORT} will be listed again`))).toBeInTheDocument();
    await user.click(within(confirm).getByRole("button", { name: "Take it back" }));
    await waitFor(() => expect(within(table(TO_CHECK)).getAllByRole("row")).toHaveLength(3));
    expect(sent(fetchMock, "DELETE")).toEqual([["/api/v1/lineage/exemptions/7", null]]);
  });

  test("with only decisions it is named after them", async () => {
    source(server([settled]));
    await card(DECIDED_TITLE);
    expect(screen.queryByRole("table", { name: TO_CHECK })).not.toBeInTheDocument();
  });

  test("when there are more rows it says so, and names no page that would narrow to them", async () => {
    source(server([totals], true));
    await card(TITLE);
    expect(screen.getByText("There are more: only 200 of them are shown here.")).toBeInTheDocument();
    expect(screen.queryByText(/Results to check” has/)).not.toBeInTheDocument();
  });

  test("there is no card while there is nothing to say", async () => {
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    source(server([]), [], queryClient);
    await waitFor(() => expect(queryClient.getQueryState(["assets", "lineageChecks", 20, "SOURCE"])?.status).toBe("success"));
    expect(screen.queryByRole("group")).not.toBeInTheDocument();
    expect(screen.queryByRole("heading")).not.toBeInTheDocument();
  });

  test("an answer that failed is said under its own title", async () => {
    source(server([]), [{ match: /\/assets\/20\/lineage-checks\?as=SOURCE$/, respond: { status: 500, body: { title: "no" } } }]);
    expect(await screen.findByText("The list could not be loaded")).toBeInTheDocument();
    expect(screen.getByRole("group", { name: TITLE })).toBeInTheDocument();
    expect(screen.queryByText(DECIDED_TITLE)).not.toBeInTheDocument();
  });

  test("the card leaves with its last row, and the keyboard goes to the page", async () => {
    const user = userEvent.setup();
    source(server([totals]));
    await card(TITLE);
    await user.click(mark(TOTALS));
    await waitFor(() => expect(screen.queryByRole("group")).not.toBeInTheDocument());
    expect(screen.getByRole("main")).toHaveFocus();
  });

  test("beside the card of the column as a result: names of their own, both read again, the keyboard stays with the one used", async () => {
    const user = userEvent.setup();
    // The same column as the result of one flow and the source of another.
    const into = { ...first, to: ref({ id: 20, name: "email", path: SOURCE, tableId: 10 }) };
    const fetchMock = render({ RESULT: server([into]), SOURCE: server([totals, report]) });
    await card(TITLE);
    await card();
    const names = (role: string) => screen.getAllByRole(role).map((element) => element.getAttribute("aria-label"));
    expect(names("group")).toEqual(["Result to check", TITLE]);
    expect(names("table")).toEqual(["To check", TO_CHECK]);
    const buttons = screen.getAllByRole("button").map((button) => button.getAttribute("aria-label"));
    expect(new Set(buttons).size).toBe(buttons.length);

    await user.click(mark(TOTALS));
    await waitFor(() => expect(within(table(TO_CHECK)).getAllByRole("row")).toHaveLength(2));
    await waitFor(() => expect(reads(fetchMock, "RESULT")).toBe(2));
    expect(reads(fetchMock, "SOURCE")).toBe(2);
    expect(within(table("To check")).getAllByRole("row")).toHaveLength(2);
    await waitFor(() => expect(screen.getByRole("group", { name: TITLE })).toHaveFocus());

    await user.click(mark(REPORT));
    await waitFor(() => expect(screen.queryByRole("group", { name: TITLE })).not.toBeInTheDocument());
    expect(screen.getByRole("group", { name: "Result to check" })).toBeInTheDocument();
    expect(screen.getByRole("main")).toHaveFocus();
  });

  test("a row that moves on the other card first does not take the keyboard from the card that was used", async () => {
    const user = userEvent.setup();
    const into = { ...first, to: ref({ id: 20, name: "email", path: SOURCE, tableId: 10 }) };
    const asResult = server([into, { ...into, from: second.from }]);
    const asSource = server([totals, outdated]);
    let answer: () => void = () => undefined;
    const held = new Promise<void>((resolve) => {
      answer = resolve;
    });
    let marked = false;
    render({ RESULT: asResult, SOURCE: asSource }, [
      {
        method: "POST",
        match: "/api/v1/assets/metadata",
        // The mark on this column answers its own row, and makes a decision about a result made from it apply again.
        respond: () => {
          marked = true;
          // What a browser does to a button that is disabled while it is loading, and jsdom does not.
          act(() => (document.activeElement as HTMLElement).blur());
          asResult.state.items = asResult.state.items.slice(1);
          asSource.state.items = [totals, { ...outdated, silentBecause: null }];
          return jsonResponse(200, { changed: 1, unchanged: 0 });
        },
      },
      {
        match: /\/assets\/20\/lineage-checks\?as=RESULT$/,
        respond: async () => {
          if (marked) await held;
          return asResult.list();
        },
      },
    ]);
    await card(TITLE);
    const used = await card();
    const button = within(used).getAllByRole("button", { name: /^Mark it too/ })[0];
    await user.click(button);
    await screen.findByRole("table", { name: "Decided: results made from this column" });
    expect(document.body).toHaveFocus();
    act(() => answer());
    await waitFor(() => expect(used).toHaveFocus());
  });
});
