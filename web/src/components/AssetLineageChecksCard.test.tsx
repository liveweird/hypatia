import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import { QueryClient } from "@tanstack/react-query";
import AssetLineageChecksCard from "./AssetLineageChecksCard";
import type { LineageCheck } from "../api/lineageChecks";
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
  const mark = () => {
    state.items = state.items.filter((row) => row.exemptionId !== null);
    return jsonResponse(200, { changed: 1, unchanged: 0 });
  };
  const exemptIt = (_url: string, init?: RequestInit) => {
    const { fromId } = JSON.parse(String(init?.body)) as { fromId: number };
    state.items = state.items.map((row) => (row.from.id === fromId ? { ...row, ...decision } : row));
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

function setup(backend: ReturnType<typeof server>, extra: MockRoute[] = [], queryClient?: QueryClient) {
  const fetchMock = mockFetch([
    ...extra,
    { match: "/api/v1/assets/20/lineage-checks", respond: backend.list },
    { method: "POST", match: "/api/v1/assets/metadata", respond: backend.mark },
    { method: "POST", match: "/api/v1/lineage/exemptions", respond: backend.exemptIt },
    { method: "DELETE", match: "/api/v1/lineage/exemptions/7", respond: backend.takeBack },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  renderWithProviders(
    <main id="main-content" tabIndex={-1}>
      <AssetLineageChecksCard column={column()} />
    </main>,
    { portals: true, queryClient },
  );
  return fetchMock;
}

type Setup = ReturnType<typeof setup>;
const reads = (fetchMock: Setup) => fetchMock.mock.calls.filter(([url]) => String(url).endsWith("/lineage-checks")).length;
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
    await waitFor(() => expect(queryClient.getQueryState(["assets", "lineageChecks", 20])?.status).toBe("success"));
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
    setup(server([]), [{ match: "/api/v1/assets/20/lineage-checks", respond: { status: 500, body: { title: "no" } } }]);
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
