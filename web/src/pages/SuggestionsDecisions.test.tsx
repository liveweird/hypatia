import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import Suggestions from "./Suggestions";
import type { Suggestion, SuggestionSkipReason } from "../api/suggestions";
import { asset, page, ref } from "../test/assetFixtures";
import { database } from "../test/databaseFixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { renderWithProviders } from "../test/render";
import { referenceSuggestion, suggestion } from "../test/suggestionFixtures";

// Deciding: ticking rows, the bar, the report, rejecting with a reason, approving anyway, editing before approving, and the keys.

const orders = ref({ id: 12, kind: "TABLE", name: "orders", path: "billing.public.orders", tableId: null });
const email = suggestion({ id: 1 });
const phone = suggestion({
  id: 2,
  asset: ref({ id: 31, name: "phone", path: "billing.public.customers.phone", tableId: 11 }),
  suggestedPath: "billing.public.customers.phone",
  text: "Where we call.",
  condition: "CHANGED_SINCE",
});
const total = suggestion({
  id: 3,
  asset: ref({ id: 41, name: "total", path: "billing.public.orders.total", tableId: 12 }),
  table: orders,
  suggestedPath: "billing.public.orders.total",
  text: "What the customer pays.",
  client: { id: 8, name: "docs-agent", revoked: false },
});
const LONG = `${"A long explanation of the column. ".repeat(12)}The end.`;

type Decision = { decided: number; changed: number; skipped: Array<{ id: number; why: SuggestionSkipReason }> };

/** The server: a list that shrinks as rows are decided, and the three decisions. `skip` says which ids the bulk decisions leave. */
function stack({
  items = [email, phone, total],
  skip = {},
  extra = [],
  fresh = {},
}: {
  items?: Suggestion[];
  skip?: Record<number, SuggestionSkipReason>;
  extra?: MockRoute[];
  fresh?: Partial<ReturnType<typeof asset>>;
} = {}) {
  let rows = [...items];
  const decide = (url: string, init?: RequestInit) => {
    const body = JSON.parse(String(init?.body)) as { ids: number[] };
    const left = body.ids.filter((id) => skip[id]);
    const done = body.ids.filter((id) => !skip[id]);
    rows = rows.filter((row) => !done.includes(row.id));
    const decision: Decision = {
      decided: done.length,
      changed: url.endsWith("/approve") ? done.length : 0,
      skipped: left.map((id) => ({ id, why: skip[id] })),
    };
    return jsonResponse(200, decision);
  };
  const fetchMock = mockFetch([
    ...extra,
    { method: "POST", match: "/api/v1/suggestions/approve", respond: decide },
    { match: "/api/v1/saved-filters", respond: () => jsonResponse(200, page([])) },
    { method: "POST", match: "/api/v1/suggestions/reject", respond: decide },
    {
      method: "POST",
      match: /\/api\/v1\/suggestions\/\d+\/approve$/,
      respond: (url) => {
        const id = Number(url.match(/suggestions\/(\d+)\//)![1]);
        rows = rows.filter((row) => row.id !== id);
        return new Response(null, { status: 204 });
      },
    },
    { match: "/api/v1/suggestions", respond: () => jsonResponse(200, page(rows)) },
    {
      match: /\/api\/v1\/assets\/\d+$/,
      respond: () =>
        jsonResponse(200, {
          asset: asset({ id: 30, kind: "COLUMN", name: "email", revision: 9, description: "What a person typed.", ...fresh }),
          keys: [],
          linkCounts: { incoming: 0, outgoing: 0 },
        }),
    },
    { match: "/api/v1/databases", respond: { status: 200, body: page([database()]) } },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}

const sent = (fetchMock: ReturnType<typeof stack>, method: string, path: string | RegExp) =>
  fetchMock.mock.calls
    .filter(([url, init]) => (init?.method ?? "GET") === method && (typeof path === "string" ? url.split("?")[0] === path : path.test(url)))
    .map(([, init]) => JSON.parse(String(init?.body)) as Record<string, unknown>);

const rowOf = async (text: string) => (await screen.findByText(text)).closest("tr")!;
const tick = (row: HTMLElement) => userEvent.setup().click(within(row).getByRole("checkbox"));

describe("deciding on suggestions", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  describe("selecting", () => {
    test("a row is ticked, and the bar says how many are selected and which of them a bulk approval would skip", async () => {
      stack();
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      expect(screen.queryByRole("region", { name: "Decide on the selected suggestions" })).not.toBeInTheDocument();
      await tick(await rowOf("The address invoices are sent to."));
      await tick(await rowOf("Where we call."));
      const bar = screen.getByRole("region", { name: "Decide on the selected suggestions" });
      expect(within(bar).getByText("2 suggestions selected")).toBeInTheDocument();
      expect(within(bar).getByRole("button", { name: "Approve 1" })).toBeEnabled();
      expect(within(bar).getByRole("button", { name: "Reject 2…" })).toBeEnabled();
      expect(screen.getByText(/1 of them needs a closer look and will be skipped/)).toBeInTheDocument();
    });

    test("when nothing selected is ready, approving is off and the bar says why", async () => {
      stack();
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await tick(await rowOf("Where we call."));
      expect(screen.getByRole("button", { name: "Approve 0" })).toBeDisabled();
      expect(screen.getByText(/Nothing selected is ready to approve/)).toBeInTheDocument();
      await userEvent.setup().click(screen.getByRole("button", { name: "Unselect it" }));
      expect(screen.queryByRole("region", { name: "Decide on the selected suggestions" })).not.toBeInTheDocument();
    });

    test("the checkbox of the table's header is this page, and the one of a group is its rows", async () => {
      const user = userEvent.setup();
      stack();
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await screen.findByText("The address invoices are sent to.");
      await user.click(screen.getByRole("checkbox", { name: "Select all 2 for customers" }));
      expect(screen.getByText("2 suggestions selected")).toBeInTheDocument();
      expect(screen.getByRole("checkbox", { name: "Select all 3 on this page" })).toBePartiallyChecked();
      await user.click(screen.getByRole("checkbox", { name: "Select all 3 on this page" }));
      expect(screen.getByText("3 suggestions selected")).toBeInTheDocument();
      await user.click(screen.getByRole("checkbox", { name: "Select all 3 on this page" }));
      expect(screen.queryByText(/suggestions selected/)).not.toBeInTheDocument();
    });

    test("a selection that spans pages says how many are on another page, and goes on being decided", async () => {
      const user = userEvent.setup();
      const second = suggestion({ id: 21, text: "On the second page.", asset: ref({ id: 51, name: "zip" }) });
      stack({
        extra: [
          {
            match: "/api/v1/suggestions",
            respond: (url) => {
              const params = new URL(url, "http://x").searchParams;
              return jsonResponse(200, params.get("page") === "2" ? page([second], 25) : page([email, phone], 25));
            },
          },
        ],
      });
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await user.click(within(await rowOf("The address invoices are sent to.")).getByRole("checkbox"));
      await user.click(await screen.findByRole("button", { name: "Next page" }));
      await user.click(within(await rowOf("On the second page.")).getByRole("checkbox"));
      expect(screen.getByText(/2 suggestions selected/)).toHaveTextContent("1 of them is on another page and will be decided too.");
    });

    test("another filter forgets the selection: its rows are not on screen any more", async () => {
      const user = userEvent.setup();
      stack();
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await tick(await rowOf("The address invoices are sent to."));
      expect(screen.getByText("1 suggestion selected")).toBeInTheDocument();
      await user.click(screen.getByRole("button", { name: /Filters/ }));
      await user.click(screen.getByRole("combobox", { name: "Show" }));
      await user.click(await screen.findByRole("option", { name: "Rejected" }));
      await waitFor(() => expect(screen.queryByText(/suggestion selected/)).not.toBeInTheDocument());
    });

    test("a cut text nobody opened is said in the bar, which can open it; opening it in the row says the same", async () => {
      const user = userEvent.setup();
      stack({ items: [suggestion({ id: 1, text: LONG }), suggestion({ id: 4, text: LONG, asset: ref({ id: 32, name: "zip" }) }), phone] });
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await screen.findAllByText(/A long explanation/);
      await user.click(screen.getAllByRole("checkbox", { name: /^Select: Set the description/ })[0]);
      await user.click(screen.getAllByRole("checkbox", { name: /^Select: Set the description/ })[1]);
      expect(screen.getByText(/2 of them have texts that are cut and that you have not opened/)).toBeInTheDocument();
      // the row's own "Show all" counts as having read it
      await user.click(screen.getAllByRole("button", { name: /^Show all/ })[0]);
      expect(screen.getByText(/1 of them has a text that is cut and that you have not opened/)).toBeInTheDocument();
      await user.click(screen.getByRole("button", { name: "Open it" }));
      expect(screen.queryByText(/that is cut and that you have not opened/)).not.toBeInTheDocument();
      expect(screen.queryAllByRole("button", { name: /^Show all/ })).toHaveLength(0);
    });

    test("a correction counts as unread only for a long note it changes, and its report reads as a correction", async () => {
      const user = userEvent.setup();
      const correction = {
        kind: "LINK" as const,
        action: "CHANGE" as const,
        linkKind: "DERIVED_FROM" as const,
        linkId: 3,
        target: ref({ id: 50, name: "id" }),
        transformation: "COPY" as const,
        text: LONG,
      };
      // one keeps the long note and changes the transformation, the other changes the note
      const kept = suggestion({ id: 1, ...correction, current: { text: LONG, origin: null, owner: null, transformation: "AGGREGATED", toadieOwner: null } });
      const rewritten = suggestion({
        id: 4,
        ...correction,
        asset: ref({ id: 32, name: "zip" }),
        current: { text: "Short.", origin: null, owner: null, transformation: "COPY", toadieOwner: null },
      });
      stack({ items: [kept, rewritten], skip: { 1: "LINK_GONE" } });
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await screen.findByText(/from Aggregated to Copied as is/);
      expect(screen.getAllByRole("button", { name: /^Show all/ })).toHaveLength(1);
      for (const box of screen.getAllByRole("checkbox", { name: /^Select: Correct a link/ })) await user.click(box);
      expect(screen.getByText(/1 of them has a text that is cut and that you have not opened/)).toBeInTheDocument();
      await user.click(screen.getByRole("button", { name: "Approve 2" }));
      const report = await screen.findByRole("group", { name: "What the decision did" });
      expect(report).toHaveTextContent("1 suggestion approved.");
      expect(report).toHaveTextContent("Correct a link (profiler). The link was removed.");
      expect(report).not.toHaveTextContent(/Remove a link/);
    });

    test("a long note that a short one would replace is unread until it is opened", async () => {
      const user = userEvent.setup();
      const shortened = suggestion({
        id: 1,
        kind: "LINK",
        action: "CHANGE",
        linkKind: "REFERENCES",
        linkId: 3,
        target: ref({ id: 50, name: "id" }),
        text: "Short.",
        current: { text: LONG, origin: null, owner: null, transformation: null, toadieOwner: null },
      });
      stack({ items: [shortened] });
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await user.click(await screen.findByRole("checkbox", { name: /^Select: Correct a link/ }));
      expect(screen.getByText(/1 of them has a text that is cut and that you have not opened/)).toBeInTheDocument();
      await user.click(screen.getByRole("button", { name: "Open it" }));
      expect(screen.queryByText(/that is cut and that you have not opened/)).not.toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Show less" })).toBeInTheDocument();
    });

    test("a long note that a correction would delete is unread until it is opened", async () => {
      const user = userEvent.setup();
      const cleared = suggestion({
        id: 1,
        kind: "LINK",
        action: "CHANGE",
        linkKind: "REFERENCES",
        linkId: 3,
        target: ref({ id: 50, name: "id" }),
        text: null,
        current: { text: LONG, origin: null, owner: null, transformation: null, toadieOwner: null },
      });
      stack({ items: [cleared] });
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      expect(await screen.findByText("no note")).toBeInTheDocument();
      await user.click(screen.getByRole("checkbox", { name: /^Select: Correct a link/ }));
      expect(screen.getByText(/1 of them has a text that is cut and that you have not opened/)).toBeInTheDocument();
      await user.click(screen.getByRole("button", { name: "Open it" }));
      expect(screen.queryByText(/that is cut and that you have not opened/)).not.toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Show less" })).toBeInTheDocument();
    });

    test.each([
      ["CHANGE", "Correct a link", "New words."],
      ["REMOVE", "Remove a link", null],
    ] as const)("neither the bar nor a key forces a %s: it takes the dialog that shows the link", async (action, words, text) => {
      const user = userEvent.setup();
      const row = suggestion({
        id: 1,
        kind: "LINK",
        action,
        linkKind: "REFERENCES",
        linkId: 3,
        target: ref({ id: 50, name: "id" }),
        text,
        condition: "CHANGED_SINCE",
        current: { text: "Typed by a person.", origin: null, owner: null, transformation: null, toadieOwner: null },
      });
      const fetchMock = stack({ items: [row] });
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await user.click(await screen.findByRole("checkbox", { name: new RegExp(`^Select: ${words}`) }));
      expect(screen.getByRole("button", { name: "Approve 0" })).toBeDisabled();
      // with the row ticked the key decides on the selection, which sends nothing either
      await user.click(screen.getByRole("button", { name: "Clear selection" }));
      fireEvent.keyDown(screen.getByRole("row", { name: new RegExp(`^${words}`) }), { key: "a" });
      const dialog = await screen.findByRole("dialog", { name: "Approve anyway" });
      await within(dialog).findByText("Typed by a person.");
      const posts = () => fetchMock.mock.calls.filter(([, init]) => init?.method === "POST");
      expect(posts()).toHaveLength(0);
      await user.click(within(dialog).getByRole("button", { name: "Approve anyway" }));
      await waitFor(() => expect(posts()).toHaveLength(1));
      expect(String(posts()[0]![0])).toMatch(/\/suggestions\/1\/approve$/);
      expect(JSON.parse(String(posts()[0]![1]?.body))).toEqual({
        revision: 9,
        force: true,
        conditionStamp: "stamp-1",
        linkSeen: { text: "Typed by a person.", transformation: null },
      });
    });

    test("the bar says when 500 are selected, the most one decision takes", async () => {
      const { default: Bar } = await import("../components/SuggestionBulkBar");
      const rows = Array.from({ length: 500 }, (_, index) => suggestion({ id: index + 1 }));
      renderWithProviders(
        <Bar
          rows={rows}
          pageIds={new Set(rows.map((row) => row.id))}
          wasOpened={() => true}
          full
          busy={false}
          onApprove={vi.fn()}
          onReject={vi.fn()}
          onClear={vi.fn()}
          onUnselect={vi.fn()}
          onOpen={vi.fn()}
        />,
      );
      expect(screen.getByText("500 suggestions selected")).toBeInTheDocument();
      expect(screen.getByText(/500 are selected, the most one decision takes/)).toBeInTheDocument();
    });

    test("what was decided has no tick and no button", async () => {
      localStorage.setItem("hypatia.viewSettings.suggestions.filter.status", JSON.stringify("APPROVED"));
      stack({ items: [suggestion({ id: 1, status: "APPROVED", condition: null, decidedByName: "Alice", decidedAt: Date.now() - 3600_000 })] });
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await screen.findByText("The address invoices are sent to.");
      expect(screen.queryByRole("checkbox")).not.toBeInTheDocument();
      expect(screen.queryByRole("button", { name: /^Approve/ })).not.toBeInTheDocument();
      expect(screen.queryByRole("button", { name: /^Reject/ })).not.toBeInTheDocument();
      expect(screen.queryByText(/Keys work in the table/)).not.toBeInTheDocument();
      expect(screen.getAllByRole("row")[1]).not.toHaveAttribute("tabindex");
    });
  });

  describe("approving and rejecting many", () => {
    test("only the rows the bar counts as ready are sent; the report names what the server left and what was not sent", async () => {
      const user = userEvent.setup();
      const fetchMock = stack({ skip: { 3: "RIVAL" } });
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await user.click(await screen.findByRole("checkbox", { name: "Select all 3 on this page" }));
      await user.click(screen.getByRole("button", { name: "Approve 2" }));
      const report = await screen.findByRole("group", { name: "What the decision did" });
      // phone needs a closer look and was announced as skipped: it is not sent, so it cannot be approved because its rival left
      expect(sent(fetchMock, "POST", "/api/v1/suggestions/approve")).toEqual([{ ids: [1, 3] }]);
      expect(report).toHaveTextContent("1 suggestion approved. The catalog changed on 1 asset.");
      expect(report).toHaveTextContent("2 suggestions were left as they were:");
      // (happy-dom reads the <wbr> a name breaks at as a space: the links are found by where they go)
      expect(within(report).getAllByRole("link").map((link) => link.getAttribute("href"))).toEqual(["/assets/41", "/assets/31"]);
      expect(report).toHaveTextContent("customers.phone");
      expect(report).toHaveTextContent("Another key suggests something different about the same thing.");
      expect(report).toHaveTextContent("It needs a closer look, so it was not sent.");
      // decided rows left, the left ones stayed, the selection is over, and the report has the focus
      await waitFor(() => expect(screen.queryByText("The address invoices are sent to.")).not.toBeInTheDocument());
      expect(screen.getByText("Where we call.")).toBeInTheDocument();
      expect(screen.queryByRole("region", { name: "Decide on the selected suggestions" })).not.toBeInTheDocument();
      expect(report).toHaveFocus();
      await user.click(within(report).getByRole("button", { name: "Dismiss" }));
      expect(screen.queryByRole("group", { name: "What the decision did" })).not.toBeInTheDocument();
    });

    test("a second click while a decision runs does nothing", async () => {
      const user = userEvent.setup();
      let release: () => void = () => undefined;
      const gate = new Promise<void>((resolve) => (release = resolve));
      const fetchMock = stack({
        extra: [
          {
            method: "POST",
            match: "/api/v1/suggestions/approve",
            respond: async () => {
              await gate;
              return jsonResponse(200, { decided: 1, changed: 1, skipped: [] });
            },
          },
        ],
      });
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await tick(await rowOf("The address invoices are sent to."));
      const approve = screen.getByRole("button", { name: "Approve 1" });
      await user.click(approve);
      await user.click(approve);
      fireEvent.click(approve);
      release();
      await screen.findByRole("group", { name: "What the decision did" });
      expect(sent(fetchMock, "POST", "/api/v1/suggestions/approve")).toHaveLength(1);
    });

    test("a request that fails keeps the selection and the rows, and says what happened", async () => {
      const user = userEvent.setup();
      stack({
        extra: [{ method: "POST", match: "/api/v1/suggestions/approve", respond: () => jsonResponse(500, { title: "Internal", status: 500 }) }],
      });
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await tick(await rowOf("The address invoices are sent to."));
      await user.click(screen.getByRole("button", { name: "Approve 1" }));
      const alert = await screen.findByRole("alert");
      expect(alert).toHaveTextContent("Nothing was decided");
      expect(alert).toHaveTextContent("The selection is kept; try again.");
      expect(screen.getByText("1 suggestion selected")).toBeInTheDocument();
      expect(screen.getByText("The address invoices are sent to.")).toBeInTheDocument();
      expect(screen.queryByRole("group", { name: "What the decision did" })).not.toBeInTheDocument();
    });

    test("rejecting asks for an optional reason that the agents read, and names the keys; the reason is trimmed", async () => {
      const user = userEvent.setup();
      const fetchMock = stack();
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await tick(await rowOf("The address invoices are sent to."));
      await tick(await rowOf("What the customer pays."));
      await user.click(screen.getByRole("button", { name: "Reject 2…" }));
      const dialog = await screen.findByRole("dialog", { name: "Reject 2 suggestions" });
      expect(dialog).toHaveTextContent(/The agent reads the reason: every key whose suggestion is among these is shown it/);
      expect(dialog).toHaveTextContent("profiler, docs-agent");
      await user.type(within(dialog).getByRole("textbox", { name: /Reason/ }), "  Too vague  ");
      await user.click(within(dialog).getByRole("button", { name: "Reject 2" }));
      await screen.findByRole("group", { name: "What the decision did" });
      expect(sent(fetchMock, "POST", "/api/v1/suggestions/reject")).toEqual([{ ids: [1, 3], reason: "Too vague" }]);
      expect(screen.getByRole("group", { name: "What the decision did" })).toHaveTextContent("2 suggestions rejected.");
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    });

    test("a rejection without a reason sends none", async () => {
      const user = userEvent.setup();
      const fetchMock = stack();
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await user.click(within(await rowOf("Where we call.")).getByRole("button", { name: /^Reject:/ }));
      const dialog = await screen.findByRole("dialog", { name: "Reject 1 suggestion" });
      expect(dialog).toHaveTextContent("the key whose suggestion this is");
      await user.click(within(dialog).getByRole("button", { name: "Reject 1" }));
      await screen.findByRole("group", { name: "What the decision did" });
      expect(sent(fetchMock, "POST", "/api/v1/suggestions/reject")).toEqual([{ ids: [2], reason: null }]);
    });

    test("an invisible character in the reason is the server's 400, shown at the field, and the modal stays", async () => {
      const user = userEvent.setup();
      stack({
        extra: [
          {
            method: "POST",
            match: "/api/v1/suggestions/reject",
            respond: () =>
              jsonResponse(400, { type: "about:blank", title: "Bad Request", status: 400, detail: "reason must not contain the invisible character U+200B" }),
          },
        ],
      });
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await user.click(within(await rowOf("Where we call.")).getByRole("button", { name: /^Reject:/ }));
      const dialog = await screen.findByRole("dialog");
      const field = within(dialog).getByRole("textbox", { name: /Reason/ });
      await user.type(field, "Too vague");
      await user.click(within(dialog).getByRole("button", { name: "Reject 1" }));
      expect(await within(dialog).findByText("reason must not contain the invisible character U+200B")).toBeInTheDocument();
      expect(field).toBeInvalid();
      // typing again withdraws what was said about the last reason
      await user.type(field, "!");
      expect(within(dialog).queryByText("reason must not contain the invisible character U+200B")).not.toBeInTheDocument();
      expect(screen.getByText("Where we call.")).toBeInTheDocument();
    });
  });

  describe("approving one", () => {
    test("approve anyway shows what is there now, read fresh, and sends force with the revision of that read", async () => {
      const user = userEvent.setup();
      const fetchMock = stack({
        fresh: { description: "What a person typed." },
        extra: [
          // the list says CHANGED_SINCE; asked again for this asset it says the same, with the row as it is now
          {
            match: "/api/v1/suggestions",
            respond: (url) =>
              jsonResponse(200, page(new URL(url, "http://x").searchParams.get("assetId") ? [{ ...phone, assetRevision: 9 }] : [email, phone, total])),
          },
        ],
      });
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await user.click(within(await rowOf("Where we call.")).getByRole("button", { name: /^Approve anyway:/ }));
      const dialog = await screen.findByRole("dialog", { name: "Approve anyway" });
      expect(await within(dialog).findByText("What a person typed.")).toBeInTheDocument();
      expect(dialog).toHaveTextContent("What is there now (read just now)");
      expect(dialog).toHaveTextContent("What would replace it");
      expect(dialog).toHaveTextContent("Where we call.");
      expect(dialog).toHaveTextContent("Somebody changed this after the agent made its suggestion");
      // the list was not the source of "now": the asset and the suggestions of the asset were asked for
      const asked = fetchMock.mock.calls.map(([url]) => url);
      expect(asked).toContain("/api/v1/assets/31");
      expect(asked.some((url) => url.includes("assetId=31") && url.includes("status=PENDING"))).toBe(true);
      await user.click(within(dialog).getByRole("button", { name: "Approve anyway" }));
      await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
      expect(sent(fetchMock, "POST", "/api/v1/suggestions/2/approve")).toEqual([{ revision: 9, force: true, conditionStamp: "stamp-1" }]);
    });

    test("a suggestion that was rejected before says who rejected it, when, and why", async () => {
      const user = userEvent.setup();
      const again = suggestion({
        id: 5,
        condition: "REJECTED_BEFORE",
        earlierRejection: { reason: "Wrong table", rejectedAt: Date.UTC(2026, 10, 3, 9, 30), rejectedByName: "Bob Builder" },
      });
      stack({ items: [again] });
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await user.click(within(await rowOf("The address invoices are sent to.")).getByRole("button", { name: /^Approve anyway:/ }));
      const dialog = await screen.findByRole("dialog");
      expect(await within(dialog).findByText(/Bob Builder/)).toBeInTheDocument();
      expect(dialog).toHaveTextContent("Wrong table");
    });

    test("when the asset changed behind the dialog the server says so, and Look again reads it anew", async () => {
      const user = userEvent.setup();
      let version = 9;
      const fetchMock = stack({
        items: [phone],
        extra: [
          {
            method: "POST",
            match: /\/api\/v1\/suggestions\/2\/approve$/,
            respond: () => jsonResponse(409, { type: "urn:hypatia:suggestion-revision-changed", title: "Conflict", status: 409 }),
          },
          {
            match: /\/api\/v1\/assets\/31$/,
            respond: () =>
              jsonResponse(200, {
                asset: asset({ id: 31, kind: "COLUMN", name: "phone", revision: version, description: version === 9 ? "Before." : "After." }),
                keys: [],
                linkCounts: { incoming: 0, outgoing: 0 },
              }),
          },
        ],
      });
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await user.click(within(await rowOf("Where we call.")).getByRole("button", { name: /^Approve anyway:/ }));
      const dialog = await screen.findByRole("dialog");
      await within(dialog).findByText("Before.");
      version = 10;
      await user.click(within(dialog).getByRole("button", { name: "Approve anyway" }));
      expect(await within(dialog).findByText(/The asset changed after you opened this/)).toBeInTheDocument();
      expect(within(dialog).getByRole("button", { name: "Approve anyway" })).toBeDisabled();
      await user.click(within(dialog).getByRole("button", { name: "Look again" }));
      expect(await within(dialog).findByText("After.")).toBeInTheDocument();
      expect(within(dialog).queryByText(/The asset changed after you opened this/)).not.toBeInTheDocument();
      await user.click(within(dialog).getByRole("button", { name: "Approve anyway" }));
      await waitFor(() => expect(sent(fetchMock, "POST", /\/suggestions\/2\/approve$/).at(-1)).toEqual({ revision: 10, force: true, conditionStamp: "stamp-1" }));
    });

    test("a row that can only be rejected has no way to approve it, and a link to a removed end neither", async () => {
      stack({
        items: [
          suggestion({ id: 1, condition: "CLASSIFICATION_GONE", kind: "CLASSIFICATION", action: "ADD", text: null }),
          suggestion({ id: 2, condition: "ASSET_REMOVED", kind: "LINK", action: "ADD", linkKind: "REFERENCES", target: ref({ id: 50, name: "id", path: "billing.public.orders.id" }) }),
        ],
      });
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await screen.findAllByRole("button", { name: /^Reject:/ });
      expect(screen.queryByRole("button", { name: /^Approve/ })).not.toBeInTheDocument();
      expect(screen.getAllByRole("button", { name: /^Reject:/ })).toHaveLength(2);
    });
  });

  describe("editing before approving", () => {
    const hidden = suggestion({ id: 6, text: "Name‌ shown‌ in the shop." });

    async function openEdit(row: HTMLElement) {
      const user = userEvent.setup();
      await user.click(within(row).getByRole("button", { name: /^More for:/ }));
      await user.click(await screen.findByRole("menuitem", { name: "Edit and approve…" }));
      return { user, dialog: await screen.findByRole("dialog", { name: "Edit and approve" }) };
    }

    test("the field starts with the agent's own text, the hidden characters are pointed out, and they can be removed", async () => {
      stack({ items: [hidden] });
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      const { user, dialog } = await openEdit(await rowOf("Name shown in the shop."));
      const field = await within(dialog).findByRole("textbox", { name: /What would replace it/ });
      expect(field).toHaveValue("Name‌ shown‌ in the shop.");
      expect(within(dialog).getByText("The text holds 2 characters you cannot see")).toBeInTheDocument();
      await user.click(within(dialog).getByRole("button", { name: "Remove them" }));
      expect(field).toHaveValue("Name shown in the shop.");
      expect(within(dialog).queryByText(/characters you cannot see/)).not.toBeInTheDocument();
    });

    test("only what was changed is sent: the text and the revision, and no force for a suggestion that is ready", async () => {
      const fetchMock = stack({ items: [hidden] });
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      const { user, dialog } = await openEdit(await rowOf("Name shown in the shop."));
      const field = await within(dialog).findByRole("textbox", { name: /What would replace it/ });
      await user.clear(field);
      await user.type(field, "The name shown in the shop.");
      await user.click(within(dialog).getByRole("button", { name: "Approve" }));
      await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
      expect(sent(fetchMock, "POST", /\/suggestions\/6\/approve$/)).toEqual([{ text: "The name shown in the shop.", revision: 9 }]);
    });

    test("approving the text as it is sends no text at all", async () => {
      const fetchMock = stack({ items: [email] });
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      const { user, dialog } = await openEdit(await rowOf("The address invoices are sent to."));
      await within(dialog).findByRole("textbox", { name: /What would replace it/ });
      await user.click(within(dialog).getByRole("button", { name: "Approve" }));
      await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
      expect(sent(fetchMock, "POST", /\/suggestions\/1\/approve$/)).toEqual([{ revision: 9 }]);
    });

    test("a blank text cannot be approved", async () => {
      stack({ items: [email] });
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      const { user, dialog } = await openEdit(await rowOf("The address invoices are sent to."));
      await user.clear(await within(dialog).findByRole("textbox", { name: /What would replace it/ }));
      expect(within(dialog).getByText(/A text cannot be blank/)).toBeInTheDocument();
      expect(within(dialog).getByRole("button", { name: "Approve" })).toBeDisabled();
    });

    test("a reference to add is edited from the row's menu and with e; one to remove has nothing to edit", async () => {
      const references: MockRoute = { match: /\/toadie-references$/, respond: { status: 200, body: { items: [] } } };
      stack({ items: [referenceSuggestion({ id: 6, text: "why" })], extra: [references] });
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      const { user, dialog } = await openEdit(await rowOf("why"));
      expect(await within(dialog).findByRole("textbox", { name: /Note on the reference/ })).toHaveValue("why");
      await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
      await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
      screen.getAllByRole("row").find((row) => row.hasAttribute("data-row-id"))!.focus();
      await user.keyboard("e");
      expect(await screen.findByRole("dialog", { name: "Edit and approve" })).toBeInTheDocument();
    });

    test("a classification and a clearing have nothing to edit", async () => {
      stack({
        items: [
          suggestion({ id: 1, kind: "CLASSIFICATION", action: "ADD", text: null }),
          suggestion({ id: 2, kind: "DESCRIPTION", action: "CLEAR", text: null, asset: ref({ id: 31, name: "phone" }) }),
          referenceSuggestion({ id: 3, action: "REMOVE" }),
        ],
      });
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await screen.findAllByRole("button", { name: /^Reject:/ });
      expect(screen.queryByRole("button", { name: /^More for:/ })).not.toBeInTheDocument();
    });
  });

  describe("the keys", () => {
    const keyed = () => stack();
    const rows = () => screen.getAllByRole("row").filter((row) => row.hasAttribute("data-row-id"));

    async function ready() {
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await screen.findByText("The address invoices are sent to.");
      return userEvent.setup();
    }

    test("one row is in the tab order, a row says what it is, and a visible line says that keys exist", async () => {
      keyed();
      await ready();
      expect(rows().map((row) => row.getAttribute("tabindex"))).toEqual(["0", "-1", "-1"]);
      expect(rows()[0]).toHaveAccessibleName("Set the description: customers.email, key profiler, 1 of 3");
      expect(screen.getByText(/Keys work in the table: Tab to a row, then \? for the list\./)).toBeInTheDocument();
    });

    test("j, k and the arrows move the focus from row to row, and Home and End go to the ends", async () => {
      keyed();
      const user = await ready();
      rows()[0].focus();
      await user.keyboard("j");
      expect(rows()[1]).toHaveFocus();
      await user.keyboard("{ArrowDown}");
      expect(rows()[2]).toHaveFocus();
      await user.keyboard("j");
      expect(rows()[2]).toHaveFocus();
      await user.keyboard("k");
      expect(rows()[1]).toHaveFocus();
      await user.keyboard("{ArrowUp}");
      expect(rows()[0]).toHaveFocus();
      await user.keyboard("{End}");
      expect(rows()[2]).toHaveFocus();
      await user.keyboard("{Home}");
      expect(rows()[0]).toHaveFocus();
      // roving: the row that has the focus is the one in the tab order
      await user.keyboard("j");
      expect(rows().map((row) => row.getAttribute("tabindex"))).toEqual(["-1", "0", "-1"]);
    });

    test("x and Space tick a row, Shift+X ticks its table, and the row says it is selected", async () => {
      keyed();
      const user = await ready();
      rows()[0].focus();
      await user.keyboard("x");
      expect(screen.getByText("1 suggestion selected")).toBeInTheDocument();
      expect(rows()[0]).toHaveAccessibleName(/, selected$/);
      await user.keyboard("x");
      expect(screen.queryByText(/suggestion selected/)).not.toBeInTheDocument();
      await user.keyboard("j");
      await user.keyboard(" ");
      expect(screen.getByText("1 suggestion selected")).toBeInTheDocument();
      await user.keyboard("{Shift>}X{/Shift}");
      expect(screen.getByText("2 suggestions selected")).toBeInTheDocument();
      await user.keyboard("{Shift>}X{/Shift}");
      expect(screen.queryByText(/suggestion selected/)).not.toBeInTheDocument();
    });

    test("a approves the selection when the focused row is in it, and the row alone when it is not, and the focus goes on to the next row", async () => {
      const fetchMock = keyed();
      const user = await ready();
      rows()[0].focus();
      await user.keyboard("a");
      await waitFor(() => expect(screen.queryByText("The address invoices are sent to.")).not.toBeInTheDocument());
      expect(sent(fetchMock, "POST", "/api/v1/suggestions/approve")).toEqual([{ ids: [1] }]);
      await waitFor(() => expect(rows()[0]).toHaveFocus());
      expect(rows()[0]).toHaveTextContent("Where we call.");
      // total is ticked and has the focus: a decides on the selection
      await user.keyboard("j");
      await user.keyboard("x");
      await user.keyboard("a");
      await waitFor(() => expect(sent(fetchMock, "POST", "/api/v1/suggestions/approve")).toHaveLength(2));
      expect(sent(fetchMock, "POST", "/api/v1/suggestions/approve")[1]).toEqual({ ids: [3] });
    });

    test("a press aimed at a row that is not selected decides on that row, not on the selection somewhere else", async () => {
      const fetchMock = keyed();
      const user = await ready();
      rows()[2].focus();
      await user.keyboard("x");
      await user.keyboard("{ArrowUp}{ArrowUp}");
      await user.keyboard("a");
      await waitFor(() => expect(sent(fetchMock, "POST", "/api/v1/suggestions/approve")).toHaveLength(1));
      expect(sent(fetchMock, "POST", "/api/v1/suggestions/approve")).toEqual([{ ids: [1] }]);
      await user.keyboard("r");
      expect(await screen.findByRole("dialog", { name: "Reject 1 suggestion" })).toBeInTheDocument();
    });

    test("a held command key acts once: only moving repeats", async () => {
      const fetchMock = keyed();
      await ready();
      rows()[0].focus();
      fireEvent.keyDown(rows()[0], { key: "a" });
      for (let i = 0; i < 5; i++) fireEvent.keyDown(rows()[0], { key: "a", repeat: true });
      await waitFor(() => expect(screen.queryByText("The address invoices are sent to.")).not.toBeInTheDocument());
      expect(sent(fetchMock, "POST", "/api/v1/suggestions/approve")).toEqual([{ ids: [1] }]);
      rows()[0].focus();
      for (const key of ["x", " ", "X", "?", "r", "e"]) fireEvent.keyDown(rows()[0], { key, repeat: true });
      expect(screen.queryByText(/suggestion selected/)).not.toBeInTheDocument();
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
      // moving does repeat
      fireEvent.keyDown(rows()[0], { key: "j", repeat: true });
      expect(rows()[1]).toHaveFocus();
    });

    test("a with nothing ready sends nothing and says so, with a selection and with a row alone", async () => {
      const fetchMock = stack({
        items: [phone, suggestion({ id: 7, condition: "CLASSIFICATION_GONE", asset: ref({ id: 33, name: "zip" }), table: null })],
      });
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await screen.findByText("Where we call.");
      const user = userEvent.setup();
      rows()[1].focus();
      await user.keyboard("a");
      expect(await screen.findByText(/cannot be approved from here, so nothing was sent/)).toBeInTheDocument();
      await user.keyboard("x");
      expect(screen.queryByText(/cannot be approved from here/)).not.toBeInTheDocument();
      await user.keyboard("a");
      expect(await screen.findByText("Nothing selected is ready to approve, so nothing was sent.")).toBeInTheDocument();
      expect(sent(fetchMock, "POST", "/api/v1/suggestions/approve")).toEqual([]);
      // e on a row that cannot be edited says so too
      rows()[1].focus();
      await user.keyboard("e");
      expect(await screen.findByText("This suggestion cannot be edited.")).toBeInTheDocument();
    });

    test("a on a row that needs a look opens approve anyway instead", async () => {
      keyed();
      const user = await ready();
      rows()[1].focus();
      await user.keyboard("a");
      expect(await screen.findByRole("dialog", { name: "Approve anyway" })).toBeInTheDocument();
    });

    test("r opens the reject dialog, and typing a letter in it does nothing to the list", async () => {
      const fetchMock = keyed();
      const user = await ready();
      rows()[0].focus();
      await user.keyboard("r");
      const dialog = await screen.findByRole("dialog", { name: "Reject 1 suggestion" });
      await user.type(within(dialog).getByRole("textbox", { name: /Reason/ }), "ajxr?");
      expect(within(dialog).getByRole("textbox", { name: /Reason/ })).toHaveValue("ajxr?");
      expect(sent(fetchMock, "POST", "/api/v1/suggestions/approve")).toEqual([]);
      expect(screen.queryByText(/suggestion selected/)).not.toBeInTheDocument();
      expect(screen.queryByRole("dialog", { name: "Keyboard shortcuts" })).not.toBeInTheDocument();
    });

    test("closing a dialog gives the focus back to the row that had it", async () => {
      keyed();
      const user = await ready();
      rows()[1].focus();
      await user.keyboard("r");
      await user.click(await screen.findByRole("button", { name: "Cancel" }));
      await waitFor(() => expect(rows()[1]).toHaveFocus());
    });

    test("e edits the row, ? lists the keys, and the list can be asked for with its button", async () => {
      const user = userEvent.setup();
      keyed();
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await screen.findByText("The address invoices are sent to.");
      rows()[0].focus();
      await user.keyboard("e");
      expect(await screen.findByRole("dialog", { name: "Edit and approve" })).toBeInTheDocument();
      await user.click(screen.getByRole("button", { name: "Cancel" }));
      await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
      rows()[0].focus();
      await user.keyboard("?");
      const help = await screen.findByRole("dialog", { name: "Keyboard shortcuts" });
      expect(within(help).getByText("Next row")).toBeInTheDocument();
      expect(within(help).getByText("Select or unselect the rows of its table")).toBeInTheDocument();
      await user.keyboard("{Escape}");
      await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
      await user.click(screen.getByRole("button", { name: "Shortcuts" }));
      expect(await screen.findByRole("dialog", { name: "Keyboard shortcuts" })).toBeInTheDocument();
    });

    test("a key with Ctrl, Meta or Alt is left to the browser", async () => {
      const fetchMock = keyed();
      const user = await ready();
      rows()[0].focus();
      await user.keyboard("{Control>}a{/Control}");
      await user.keyboard("{Meta>}x{/Meta}");
      await user.keyboard("{Alt>}r{/Alt}");
      await user.keyboard("{Control>}j{/Control}");
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
      expect(screen.queryByText(/suggestion selected/)).not.toBeInTheDocument();
      expect(rows()[0]).toHaveFocus();
      expect(sent(fetchMock, "POST", "/api/v1/suggestions/approve")).toEqual([]);
    });

    test("the keys do nothing in a field of the page, and a button or a checkbox in a row keeps its own keys", async () => {
      const fetchMock = keyed();
      const user = await ready();
      // a field of the page (the filters' text input)
      await user.click(screen.getByRole("button", { name: /Filters/ }));
      const field = await screen.findByRole("textbox", { name: "Asset or suggested text" });
      await user.type(field, "ajxr");
      expect(screen.queryByText(/suggestion selected/)).not.toBeInTheDocument();
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
      // a checkbox: Space ticks it once, as a checkbox does, and the row does not tick twice
      const box = within(rows()[0]).getByRole("checkbox");
      box.focus();
      await user.keyboard(" ");
      expect(screen.getByText("1 suggestion selected")).toBeInTheDocument();
      // a button in the row: "a" typed there is not "approve"
      within(rows()[0]).getByRole("button", { name: /^Reject:/ }).focus();
      await user.keyboard("a");
      expect(sent(fetchMock, "POST", "/api/v1/suggestions/approve")).toEqual([]);
    });
  });
});

describe("what is on screen while the real rows are on their way", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  const second = suggestion({ id: 21, text: "On the second page.", asset: ref({ id: 51, name: "zip" }) });

  function paged(gate: Promise<void>) {
    return stack({
      extra: [
        {
          match: "/api/v1/suggestions",
          respond: async (url) => {
            const params = new URL(url, "http://x").searchParams;
            if (params.get("page") === "2") {
              await gate;
              return jsonResponse(200, page([second], 25));
            }
            return jsonResponse(200, page([email, phone], 25));
          },
        },
      ],
    });
  }

  test("the earlier page cannot be ticked, decided on or reached by a key until the new one is there", async () => {
    const user = userEvent.setup();
    let release: () => void = () => undefined;
    const fetchMock = paged(new Promise<void>((resolve) => (release = resolve)));
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    const first = await rowOf("The address invoices are sent to.");
    await user.click(within(first).getByRole("checkbox"));
    await user.click(await screen.findByRole("button", { name: "Next page" }));
    const table = screen.getByRole("table", { name: "Suggestions" });
    await waitFor(() => expect(table).toHaveAttribute("aria-busy", "true"));
    // what is shown is a picture: its rows are inert, the buttons off, and the page's own tick off
    expect(within(table).getAllByRole("rowgroup").filter((group) => group.tagName === "TBODY").every((group) => group.hasAttribute("inert"))).toBe(true);
    expect(within(table).getByRole("checkbox", { name: /^Select all 2 on this page/ })).toBeDisabled();
    expect(screen.getByRole("button", { name: "Approve 1" })).toBeDisabled();
    expect(within(first).getByRole("button", { name: /^Approve:/ })).toBeDisabled();
    // events that reach it anyway change nothing
    const phoneRow = screen.getByText("Where we call.").closest("tr")!;
    fireEvent.click(within(phoneRow).getByRole("checkbox"));
    fireEvent.keyDown(phoneRow, { key: "x" });
    fireEvent.keyDown(first, { key: "a" });
    expect(screen.getByText("1 suggestion selected")).toBeInTheDocument();
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(sent(fetchMock, "POST", "/api/v1/suggestions/approve")).toEqual([]);
    // the bar does not take the earlier page for what is on screen
    expect(screen.queryByText(/on another page/)).not.toBeInTheDocument();
    release();
    await screen.findByText("On the second page.");
    expect(screen.getByRole("table", { name: "Suggestions" })).toHaveAttribute("aria-busy", "false");
    expect(screen.getByText(/1 suggestion selected/)).toHaveTextContent("1 of them is on another page");
    await user.click(within(screen.getByText("On the second page.").closest("tr")!).getByRole("checkbox"));
    expect(screen.getByText(/2 suggestions selected/)).toBeInTheDocument();
  });

  test("the cut text of a row on another page is not opened from here, and counts as read only where it was open", async () => {
    const user = userEvent.setup();
    const long1 = suggestion({ id: 1, text: LONG });
    const long2 = suggestion({ id: 21, text: LONG, asset: ref({ id: 51, name: "zip" }) });
    stack({
      extra: [
        {
          match: "/api/v1/suggestions",
          respond: (url) => jsonResponse(200, page(new URL(url, "http://x").searchParams.get("page") === "2" ? [long2] : [long1], 25)),
        },
      ],
    });
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await user.click(await screen.findByRole("checkbox", { name: /^Select: Set the description/ }));
    await user.click(await screen.findByRole("button", { name: "Next page" }));
    await waitFor(() => expect(screen.getByRole("checkbox", { name: /zip/ })).toBeInTheDocument());
    await user.click(screen.getByRole("checkbox", { name: /zip/ }));
    expect(screen.getByText(/2 of them have texts that are cut and that you have not opened/)).toHaveTextContent(
      "1 of them is on another page: read it there.",
    );
    // "Open it" opens the one that is on the page: the other is not on the screen and stays unread
    await user.click(screen.getByRole("button", { name: "Open it" }));
    expect(screen.getByText(/1 of them has a text that is cut and that you have not opened/)).toHaveTextContent("1 of them is on another page");
    expect(screen.queryByRole("button", { name: "Open it" })).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: /^Show less/ })).toBeInTheDocument();
  });
});

describe("approving one that stopped waiting", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  const refused = (status: number, type?: string): MockRoute => ({
    method: "POST",
    match: /\/api\/v1\/suggestions\/2\/approve$/,
    respond: () => jsonResponse(status, { type, title: "No", status }),
  });
  const listCalls = (fetchMock: ReturnType<typeof stack>) =>
    fetchMock.mock.calls.filter(([url]) => url.startsWith("/api/v1/suggestions?") && !url.includes("assetId")).length;

  test.each([
    ["it is deleted (404)", refused(404)],
    ["it was decided meanwhile (409)", refused(409, "urn:hypatia:suggestion-not-pending")],
  ])("when %s the dialog says it no longer waits, offers only to close, and the list is read again", async (_name, route) => {
    const user = userEvent.setup();
    const fetchMock = stack({ items: [phone], extra: [route] });
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await user.click(within(await rowOf("Where we call.")).getByRole("button", { name: /^Approve anyway:/ }));
    const dialog = await screen.findByRole("dialog");
    await within(dialog).findByText("What is there now (read just now)");
    const before = listCalls(fetchMock);
    await user.click(within(dialog).getByRole("button", { name: "Approve anyway" }));
    expect(await within(dialog).findByText(/no longer waits/)).toBeInTheDocument();
    expect(within(dialog).queryByRole("button", { name: "Approve anyway" })).not.toBeInTheDocument();
    expect(within(dialog).queryByRole("button", { name: "Look again" })).not.toBeInTheDocument();
    // the cross of the dialog and the one button of its foot, which has taken the place of Cancel and Approve
    expect(within(dialog).getAllByRole("button", { name: "Close" })).toHaveLength(2);
    expect(within(dialog).queryByRole("button", { name: "Cancel" })).not.toBeInTheDocument();
    await waitFor(() => expect(listCalls(fetchMock)).toBeGreaterThan(before));
  });

  test("a suggestion that is not among what waits is gone, and the stale row of the list is not shown as if it did", async () => {
    const user = userEvent.setup();
    stack({
      items: [phone],
      extra: [
        {
          match: "/api/v1/suggestions",
          respond: (url) => jsonResponse(200, new URL(url, "http://x").searchParams.get("assetId") ? page([]) : page([phone])),
        },
      ],
    });
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await user.click(within(await rowOf("Where we call.")).getByRole("button", { name: /^Approve anyway:/ }));
    const dialog = await screen.findByRole("dialog");
    expect(await within(dialog).findByText(/no longer waits/)).toBeInTheDocument();
    expect(within(dialog).queryByText("What would replace it")).not.toBeInTheDocument();
    expect(within(dialog).queryByRole("button", { name: "Approve anyway" })).not.toBeInTheDocument();
  });

  test("an asset with more than one page of waiting suggestions is not taken for gone: the page that has it is looked up", async () => {
    const user = userEvent.setup();
    const others = Array.from({ length: 100 }, (_, index) => suggestion({ id: 1000 + index }));
    const fetchMock = stack({
      items: [phone],
      extra: [
        {
          match: "/api/v1/suggestions",
          respond: (url) => {
            const params = new URL(url, "http://x").searchParams;
            if (!params.get("assetId")) return jsonResponse(200, page([phone]));
            return jsonResponse(200, params.get("page") === "2" ? page([phone], 150) : page(others, 150));
          },
        },
      ],
    });
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await user.click(within(await rowOf("Where we call.")).getByRole("button", { name: /^Approve anyway:/ }));
    const dialog = await screen.findByRole("dialog");
    expect(await within(dialog).findByText("What would replace it")).toBeInTheDocument();
    expect(within(dialog).queryByText(/no longer waits/)).not.toBeInTheDocument();
    expect(fetchMock.mock.calls.some(([url]) => url.includes("assetId=31") && url.includes("page=2"))).toBe(true);
  });

  test("an edit of a value that is already so is a change over what somebody wrote, and needs force; approving it unedited does not", async () => {
    const user = userEvent.setup();
    const already = suggestion({ id: 8, condition: "ALREADY_SO", text: "Same as now." });
    const fetchMock = stack({ items: [already] });
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    const open = async () => {
      await user.click(within(await rowOf("Same as now.")).getByRole("button", { name: /^More for:/ }));
      await user.click(await screen.findByRole("menuitem", { name: "Edit and approve…" }));
      return screen.findByRole("dialog", { name: "Edit and approve" });
    };
    const dialog = await open();
    const field = await within(dialog).findByRole("textbox", { name: /What would replace it/ });
    await user.type(field, " More.");
    expect(within(dialog).getByRole("button", { name: "Approve anyway" })).toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: "Approve anyway" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(sent(fetchMock, "POST", /\/suggestions\/8\/approve$/)).toEqual([{ text: "Same as now. More.", revision: 9, force: true, conditionStamp: "stamp-1" }]);
  });

  test("approving a value that is already so, unedited, sends no force", async () => {
    const user = userEvent.setup();
    const already = suggestion({ id: 9, condition: "ALREADY_SO", text: "Same as now." });
    const fetchMock = stack({ items: [already] });
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await user.click(within(await rowOf("Same as now.")).getByRole("button", { name: /^More for:/ }));
    await user.click(await screen.findByRole("menuitem", { name: "Edit and approve…" }));
    const dialog = await screen.findByRole("dialog", { name: "Edit and approve" });
    await within(dialog).findByRole("textbox", { name: /What would replace it/ });
    await user.click(within(dialog).getByRole("button", { name: "Approve" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(sent(fetchMock, "POST", /\/suggestions\/9\/approve$/)).toEqual([{ revision: 9 }]);
  });
});

describe("what a decision leaves behind", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  const failing: MockRoute = { method: "POST", match: "/api/v1/suggestions/approve", respond: () => jsonResponse(500, { title: "Internal", status: 500 }) };

  test("a failure alert goes with its Dismiss, and with the next thing the person does", async () => {
    const user = userEvent.setup();
    stack({ extra: [failing] });
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await tick(await rowOf("The address invoices are sent to."));
    await user.click(screen.getByRole("button", { name: "Approve 1" }));
    const alert = await screen.findByRole("alert");
    await user.click(within(alert).getByRole("button", { name: "Dismiss" }));
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(screen.getByText("1 suggestion selected")).toBeInTheDocument();
    // again, and now a tick elsewhere is the next thing
    await user.click(screen.getByRole("button", { name: "Approve 1" }));
    await screen.findByRole("alert");
    await user.click(within(await rowOf("What the customer pays.")).getByRole("checkbox"));
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("a failure shown in the reject dialog is gone with Cancel, and does not wait on the page", async () => {
    const user = userEvent.setup();
    stack({ extra: [{ method: "POST", match: "/api/v1/suggestions/reject", respond: () => jsonResponse(500, { title: "Internal", status: 500 }) }] });
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await user.click(within(await rowOf("Where we call.")).getByRole("button", { name: /^Reject:/ }));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Reject 1" }));
    expect(await within(dialog).findByText("Nothing was decided")).toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("closing a dialog never takes the focus to the report of an earlier decision", async () => {
    const user = userEvent.setup();
    stack();
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await user.click(within(await rowOf("The address invoices are sent to.")).getByRole("button", { name: /^Approve:/ }));
    const report = await screen.findByRole("group", { name: "What the decision did" });
    await waitFor(() => expect(report).toHaveFocus());
    const row = (await rowOf("Where we call.")) as HTMLElement;
    row.focus();
    await user.keyboard("r");
    await user.click(await screen.findByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(row).toHaveFocus());
    expect(report).not.toHaveFocus();
  });

  test("while a decision runs the buttons, the bar, the ticks and the keys do nothing", async () => {
    const user = userEvent.setup();
    let release: () => void = () => undefined;
    const gate = new Promise<void>((resolve) => (release = resolve));
    const fetchMock = stack({
      extra: [
        {
          method: "POST",
          match: "/api/v1/suggestions/approve",
          respond: async () => {
            await gate;
            return jsonResponse(200, { decided: 1, changed: 1, skipped: [] });
          },
        },
      ],
    });
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await tick(await rowOf("The address invoices are sent to."));
    await user.click(screen.getByRole("button", { name: "Approve 1" }));
    const totalRow = await rowOf("What the customer pays.");
    await waitFor(() => expect(within(totalRow).getByRole("button", { name: /^Approve:/ })).toBeDisabled());
    expect(screen.getByRole("button", { name: "Approve 1" })).toBeDisabled();
    expect(screen.getByRole("button", { name: /^Reject 1/ })).toBeDisabled();
    fireEvent.click(within(totalRow).getByRole("checkbox"));
    fireEvent.keyDown(totalRow, { key: "a" });
    fireEvent.keyDown(totalRow, { key: "r" });
    expect(screen.getByText("1 suggestion selected")).toBeInTheDocument();
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    release();
    await screen.findByRole("group", { name: "What the decision did" });
    expect(sent(fetchMock, "POST", "/api/v1/suggestions/approve")).toEqual([{ ids: [1] }]);
  });
});

describe("the table for assistive technology", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("every element that stacks on a phone says its role, because display takes the implicit one away", async () => {
    stack();
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await screen.findByText("The address invoices are sent to.");
    const table = screen.getByRole("table", { name: "Suggestions" });
    const roleOf = (selector: string) => [...table.querySelectorAll(selector)].map((element) => element.getAttribute("role"));
    expect(table.getAttribute("role")).toBe("table");
    expect(new Set(roleOf("thead, tbody"))).toEqual(new Set(["rowgroup"]));
    expect(new Set(roleOf("tr"))).toEqual(new Set(["row"]));
    expect(new Set(roleOf("td"))).toEqual(new Set(["cell"]));
    expect(new Set(roleOf("thead th"))).toEqual(new Set(["columnheader"]));
    expect(new Set(roleOf("tbody th"))).toEqual(new Set(["rowheader"]));
  });

  test("the region that announces a decision is in the page before there is anything to announce", async () => {
    stack();
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    await screen.findByText("The address invoices are sent to.");
    const polite = screen.getAllByRole("status").find((element) => element.getAttribute("aria-live") === "polite");
    expect(polite).toBeDefined();
    expect(polite).toBeEmptyDOMElement();
    await userEvent.setup().click(within(await rowOf("The address invoices are sent to.")).getByRole("button", { name: /^Approve:/ }));
    expect(await within(polite!).findByRole("group", { name: "What the decision did" })).toBeInTheDocument();
  });
});

describe("the long notes of a suggested reference to Toadie", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  const warning = "1 of them has a text that is cut and that you have not opened.";

  test("an agent's note that nobody opened is warned about", async () => {
    stack({ items: [referenceSuggestion({ id: 4, text: LONG })] });
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    const user = userEvent.setup();
    await user.click(await screen.findByRole("checkbox", { name: "Select: Add a Toadie reference, customers" }));
    expect(screen.getByText(warning)).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Open it" }));
    expect(screen.queryByText(warning)).not.toBeInTheDocument();
  });

  test("the note that a removal would delete is warned about until it is opened", async () => {
    const current = { text: LONG, origin: null, owner: null, transformation: null, toadieOwner: null };
    stack({ items: [referenceSuggestion({ id: 4, action: "REMOVE", current })] });
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    const user = userEvent.setup();
    await user.click(await screen.findByRole("checkbox", { name: "Select: Remove a Toadie reference, customers" }));
    expect(screen.getByText(warning)).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: /^Show all/ }));
    expect(screen.queryByText(warning)).not.toBeInTheDocument();
  });

  test("so is the note of a link that a removal would delete", async () => {
    const current = { text: LONG, origin: null, owner: null, transformation: null, toadieOwner: null };
    stack({ items: [suggestion({ id: 4, kind: "LINK", action: "REMOVE", linkKind: "DERIVED_FROM", linkId: 9, text: null, current })] });
    renderWithProviders(<Suggestions />, { route: "/suggestions" });
    const user = userEvent.setup();
    await user.click(await screen.findByRole("checkbox", { name: /^Select: .*customers\.email$/ }));
    expect(screen.getByText(warning)).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: /^Show all/ }));
    expect(screen.queryByText(warning)).not.toBeInTheDocument();
  });
});
