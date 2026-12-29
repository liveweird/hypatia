import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { QueryClient } from "@tanstack/react-query";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import Suggestions from "./Suggestions";
import type { Suggestion, SuggestionSkipReason } from "../api/suggestions";
import { ownerRef, page, ref } from "../test/assetFixtures";
import { jsonResponse, mockFetch } from "../test/http";
import { renderWithProviders } from "../test/render";
import { referenceSuggestion, suggestedReference, suggestion } from "../test/suggestionFixtures";
import { assetDetail } from "../test/graphFixtures";

// Deciding everything the filters find: the rows are loaded first and counted in a dialog, then decided in batches of 500.

const LONG = `${"A long explanation of the column. ".repeat(12)}The end.`;
const KEY = "hypatia.viewSettings.suggestions.filter";

/** The n-th waiting suggestion: its own column, its own text, ready to approve. */
const row = (id: number, overrides: Partial<Suggestion> = {}): Suggestion =>
  suggestion({
    id,
    asset: ref({ id: 1000 + id, name: `col${id}`, path: `billing.public.customers.col${id}`, tableId: 11 }),
    suggestedPath: `billing.public.customers.col${id}`,
    text: `Text ${id}.`,
    ...overrides,
  });
const rows = (count: number, make: (id: number) => Suggestion = row) => Array.from({ length: count }, (_, index) => make(index + 1));

type Posted = { kind: "approve" | "reject"; ids: number[]; reason?: string | null };

/**
 * A server with these waiting rows: lists them by id (the page's own list in the same order), narrows by `kind` and `clientId`,
 * and decides what is posted (the rows leave the list) unless `answer` says otherwise for that call (counted from 1).
 */
function serve(
  waiting: Suggestion[],
  {
    skip = {},
    answer,
  }: {
    skip?: Record<number, SuggestionSkipReason>;
    answer?: (call: number, posted: Posted) => Response | Promise<Response> | undefined;
  } = {},
) {
  let rest = [...waiting];
  const posts: Posted[] = [];
  const decide = (kind: "approve" | "reject") => async (_url: string, init?: RequestInit) => {
    const body = JSON.parse(String(init?.body)) as { ids: number[]; reason?: string | null };
    const posted: Posted = { kind, ...body };
    posts.push(posted);
    const custom = answer?.(posts.length, posted);
    if (custom) return custom;
    const left = body.ids.filter((id) => skip[id]);
    const done = body.ids.filter((id) => !skip[id]);
    rest = rest.filter((item) => !done.includes(item.id));
    return jsonResponse(200, {
      decided: done.length,
      changed: kind === "approve" ? done.length : 0,
      skipped: left.map((id) => ({ id, why: skip[id] })),
    });
  };
  const fetchMock = mockFetch([
    { method: "POST", match: "/api/v1/suggestions/approve", respond: decide("approve") },
    { method: "POST", match: "/api/v1/suggestions/reject", respond: decide("reject") },
    {
      match: "/api/v1/suggestions",
      respond: (url) => {
        const query = new URL(url, "http://x").searchParams;
        const found = rest.filter(
          (item) =>
            (!query.get("kind") || item.kind === query.get("kind")) && (!query.get("clientId") || item.client.id === Number(query.get("clientId"))),
        );
        const size = Number(query.get("pageSize"));
        const from = (Number(query.get("page")) - 1) * size;
        return jsonResponse(200, { items: found.slice(from, from + size), page: Number(query.get("page")), pageSize: size, total: found.length });
      },
    },
    { match: "/api/v1/databases", respond: { status: 200, body: page([]) } },
    // The two ends of a line of the graph's suggested links are named by the API.
    { match: "/api/v1/assets/10", respond: { status: 200, body: assetDetail({ id: 10, kind: "TABLE", name: "customers", path: "billing.public.customers" }) } },
    { match: "/api/v1/assets/11", respond: { status: 200, body: assetDetail({ id: 11, kind: "TABLE", name: "orders", path: "billing.public.orders" }) } },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  return { fetchMock, posts };
}

const listCalls = (fetchMock: ReturnType<typeof serve>["fetchMock"], pageSize: number) =>
  fetchMock.mock.calls
    .filter(([url, init]) => (init?.method ?? "GET") === "GET" && url.startsWith("/api/v1/suggestions?"))
    .map(([url]) => new URL(url, "http://x").searchParams)
    .filter((query) => query.get("pageSize") === String(pageSize));

const gate = () => {
  let release: () => void = () => undefined;
  const promise = new Promise<void>((resolve) => (release = resolve));
  return { promise, release };
};
const ok = (decided: number) => jsonResponse(200, { decided, changed: decided, skipped: [] });
const openButton = (name: RegExp | string = /^Decide all .* found…$/) => screen.findByRole("button", { name });
const dialog = () => screen.findByRole("dialog");

describe("deciding all that the filters find", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  describe("the button", () => {
    test("is offered while more are found than the page shows, with their number", async () => {
      serve(rows(45));
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      expect(await openButton()).toHaveAccessibleName("Decide all 45 found…");
      expect(await openButton("Decide all 45 found…")).toBeEnabled();
    });

    test("is not offered when everything found is on the page", async () => {
      serve(rows(15));
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await screen.findByText("Text 15.");
      expect(screen.queryByRole("button", { name: /Decide all/ })).not.toBeInTheDocument();
    });

    test("is not offered for what was decided already", async () => {
      localStorage.setItem(`${KEY}.status`, JSON.stringify("APPROVED"));
      serve(rows(45));
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await screen.findByText("Text 1.");
      expect(screen.queryByRole("button", { name: /Decide all/ })).not.toBeInTheDocument();
    });
  });

  describe("loading what is found", () => {
    test("reads the rows with the filters of the screen first (100 a page, by id) and sends no decision and no filter", async () => {
      localStorage.setItem(`${KEY}.client`, JSON.stringify({ id: 7, label: "profiler" }));
      localStorage.setItem(`${KEY}.kind`, JSON.stringify("DESCRIPTION"));
      const { fetchMock, posts } = serve(rows(230));
      const user = userEvent.setup();
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await user.click(await openButton());
      await dialog();
      expect(await screen.findByText("230 waiting suggestions were found by the filters on screen.")).toBeInTheDocument();
      const loading = listCalls(fetchMock, 100);
      expect(loading.map((query) => query.get("page"))).toEqual(["1", "2", "3"]);
      expect(loading.every((query) => query.get("sort") === "id" && query.get("status") === "PENDING")).toBe(true);
      expect(loading.every((query) => query.get("kind") === "DESCRIPTION" && query.get("clientId") === "7")).toBe(true);
      expect(posts).toEqual([]);
    });

    test("Cancel while loading closes the dialog, decides nothing and gives the focus back to the button", async () => {
      const held = gate();
      const { fetchMock, posts } = serve(rows(230));
      const user = userEvent.setup();
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      const open = await openButton();
      // the second page of the loading is on its way
      const answer = fetchMock.getMockImplementation()!;
      fetchMock.mockImplementation(async (url: string, init?: RequestInit) => {
        if (new URL(url, "http://x").searchParams.get("page") === "2" && url.includes("pageSize=100")) await held.promise;
        return answer(url, init);
      });
      await user.click(open);
      const loading = await dialog();
      expect(within(loading).getByRole("status")).toHaveTextContent("Loading the suggestions: 100 of 230…");
      expect(within(loading).getByRole("button", { name: "Cancel" })).toHaveFocus();
      await user.click(within(loading).getByRole("button", { name: "Cancel" }));
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
      held.release();
      await waitFor(() => expect(open).toHaveFocus());
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
      expect(posts).toEqual([]);
    });

    test("a click twice is one loading", async () => {
      const { fetchMock } = serve(rows(130));
      const user = userEvent.setup();
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      const open = await openButton();
      await user.dblClick(open);
      await dialog();
      await screen.findByText("130 waiting suggestions were found by the filters on screen.");
      expect(listCalls(fetchMock, 100).filter((query) => query.get("page") === "1")).toHaveLength(1);
    });

    test("a loading that fails says so and decides nothing", async () => {
      const { fetchMock, posts } = serve(rows(130));
      const user = userEvent.setup();
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      const open = await openButton();
      const answer = fetchMock.getMockImplementation()!;
      fetchMock.mockImplementation(async (url: string, init?: RequestInit) =>
        url.includes("pageSize=100") ? jsonResponse(500, { title: "Boom", status: 500 }) : answer(url, init),
      );
      await user.click(open);
      const failed = await dialog();
      expect(await within(failed).findByText("Could not load the suggestions")).toBeInTheDocument();
      expect(failed).toHaveTextContent("Nothing was decided.");
      expect(posts).toEqual([]);
    });
  });

  describe("the dialog before anything is decided", () => {
    const mixed = (id: number): Suggestion => {
      if (id <= 5) return row(id, { kind: "ORIGIN", text: null, origin: "MANUAL_INPUT" });
      if (id <= 10) return row(id, { condition: "RIVAL" });
      if (id <= 13) return row(id, { text: LONG });
      return row(id);
    };

    test("says how many of each kind, how many an approval leaves, which filters are in force and how many long texts nobody opened", async () => {
      localStorage.setItem(`${KEY}.client`, JSON.stringify({ id: 7, label: "profiler" }));
      localStorage.setItem(`${KEY}.q`, JSON.stringify("col"));
      const { posts } = serve(rows(130, mixed));
      const user = userEvent.setup();
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await user.click(await openButton());
      const review = await dialog();
      await within(review).findByText("130 waiting suggestions were found by the filters on screen.");
      expect(within(review).getByRole("group", { name: "How many of each kind" })).toHaveTextContent("Description: 125");
      expect(within(review).getByRole("group", { name: "How many of each kind" })).toHaveTextContent("Origin: 5");
      expect(within(review).getByText("125 can be approved.")).toBeInTheDocument();
      expect(within(review).getByText(/^5 need a closer look, so an approval leaves them waiting/)).toBeInTheDocument();
      expect(within(review).getByText(/^3 of the suggestions to be approved have long texts that were shown cut off and that nobody opened in full\. They are approved as they are\./)).toBeInTheDocument();
      const filters = within(review).getByRole("list", { name: "Filters in force:" });
      expect(within(filters).getAllByRole("listitem").map((item) => item.textContent)).toEqual([
        expect.stringContaining("Asset or suggested text: col"),
        expect.stringContaining("Key: profiler"),
      ]);
      expect(within(review).getByText(/in batches of at most 500, one after the other/)).toBeInTheDocument();
      expect(within(review).getByText(/Suggestions that arrive after this list was loaded are not part of it/)).toBeInTheDocument();
      expect(within(review).getByRole("button", { name: "Approve 125" })).toBeEnabled();
      expect(within(review).getByRole("button", { name: "Reject all 130…" })).toBeEnabled();
      // the dialog has the focus' attention, and the page behind it is not touched
      expect(posts).toEqual([]);
    });

    test("a long text that was opened in the list is not counted as unread", async () => {
      serve(rows(130, mixed));
      const user = userEvent.setup();
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await user.click((await screen.findAllByRole("button", { name: /^Show all/ }))[0]);
      await user.click(await openButton());
      const review = await dialog();
      expect(await within(review).findByText(/^2 of the suggestions to be approved have long texts/)).toBeInTheDocument();
    });

    test("warns about the ones that can change an owner, and shows which", async () => {
      const reference = suggestedReference({ ownerEffect: { toadieOwnerNow: null, toadieOwnerThen: ownerRef({ name: "Payments" }) } });
      serve(rows(130, (id) => (id > 128 ? referenceSuggestion({ id, reference }) : row(id))));
      const user = userEvent.setup();
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await user.click(await openButton());
      const review = await dialog();
      expect(await within(review).findByText("2 of them can change who owns an asset and what is below it.")).toBeInTheDocument();
      await user.click(within(review).getByRole("button", { name: "Show them" }));
      expect(within(review).getAllByText(/Toadie gives this asset the owner Payments\./)).toHaveLength(2);
      expect(within(review).getByRole("button", { name: "Approve 130" })).toBeEnabled();
    });

    test("warns about owners other than Toadie's, and shows which", async () => {
      const current = { text: null, origin: null, owner: null, transformation: null, toadieOwner: ownerRef({ name: "Payments" }) };
      const differing = { kind: "OWNER" as const, text: null, owner: ownerRef({ id: 4, name: "Data platform" }), current };
      serve(rows(130, (id) => (id > 128 ? row(id, differing) : row(id))));
      const user = userEvent.setup();
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await user.click(await openButton());
      const review = await dialog();
      expect(
        await within(review).findByText("2 of them set an owner other than the one Toadie names, so their assets then wait under Owners to decide."),
      ).toBeInTheDocument();
      await user.click(within(review).getByRole("button", { name: "Show them" }));
      expect(within(review).getAllByText(/Toadie names Payments for this asset/)).toHaveLength(2);
      expect(within(review).getByRole("button", { name: "Approve 130" })).toBeEnabled();
    });

    test("warns about several on one asset that alone change nothing, and names it", async () => {
      serve(rows(130, (id) => (id > 128 ? referenceSuggestion({ id, action: "REMOVE" }) : row(id))));
      const user = userEvent.setup();
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await user.click(await openButton());
      const review = await dialog();
      expect(await within(review).findByText(/^1 asset has more than one “Same as” suggestion among these/)).toBeInTheDocument();
      await user.click(within(review).getByRole("button", { name: "Show them" }));
      const list = within(review).getByRole("group", { name: "What they can do to owners" });
      expect(list).toHaveTextContent("billing.public.customers: 2 of these are about this asset.");
      expect(list.style.overflowY).toBe("auto");
    });

    test("with no filter it says so, and with nothing ready approving is off but rejecting is not", async () => {
      serve(rows(40, (id) => row(id, { condition: "CHANGED_SINCE" })));
      const user = userEvent.setup();
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await user.click(await openButton());
      const review = await dialog();
      expect(await within(review).findByText("No filters: every waiting suggestion is in this run.")).toBeInTheDocument();
      expect(within(review).getByRole("button", { name: "Approve 0" })).toBeDisabled();
      expect(within(review).getByRole("button", { name: "Reject all 40…" })).toBeEnabled();
    });

    test("Cancel decides nothing, and the focus goes back to the button", async () => {
      const { posts } = serve(rows(130));
      const user = userEvent.setup();
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      const open = await openButton();
      await user.click(open);
      const review = await dialog();
      await within(review).findByText("130 waiting suggestions were found by the filters on screen.");
      await user.click(within(review).getByRole("button", { name: "Cancel" }));
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
      await waitFor(() => expect(open).toHaveFocus());
      expect(posts).toEqual([]);
      expect(screen.queryByRole("group", { name: "What the decision did" })).not.toBeInTheDocument();
    });

    test("more found than 2,000 says so plainly, and the run takes the first 2,000 only", async () => {
      const { posts } = serve(rows(2350));
      const user = userEvent.setup();
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await user.click(await openButton("Decide all 2,350 found…"));
      const review = await dialog();
      expect(await within(review).findByText(/^The filters found 2,350\. One run takes at most 2,000, the oldest first, so 350 are not in this run\./)).toBeInTheDocument();
      expect(review).toHaveTextContent("Decide all 2,000 found");
      await user.click(within(review).getByRole("button", { name: "Approve 2,000" }));
      const report = await screen.findByRole("group", { name: "What the decision did" });
      expect(report).toHaveTextContent("2,000 suggestions approved.");
      expect(posts.map((post) => post.ids.length)).toEqual([500, 500, 500, 500]);
      expect(Math.max(...posts.flatMap((post) => post.ids))).toBe(2000);
      // what was left is still waiting, and the button says so
      expect(await openButton("Decide all 350 found…")).toBeInTheDocument();
    });
  });

  describe("what stays out of reach while the dialog is up", () => {
    test("the bar, a row's button and the a and r keys send nothing while the rows load, while they are looked at and while the run goes on", async () => {
      const loadGate = gate();
      const postGate = gate();
      const { fetchMock, posts } = serve(rows(1203), {
        answer: (call, posted) => (call === 1 ? postGate.promise.then(() => ok(posted.ids.length)) : undefined),
      });
      const user = userEvent.setup();
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      const first = (await screen.findByText("Text 1.")).closest("tr")!;
      await user.click(within(first).getByRole("checkbox"));
      await user.click(within(screen.getByText("Text 2.").closest("tr")!).getByRole("checkbox"));
      expect(screen.getByText("2 suggestions selected")).toBeInTheDocument();

      /** Everything that could decide the two ticked rows, pressed anyway: the page is behind a dialog, but events still reach it. */
      const poke = (expectedPosts: number) => {
        const bar = screen.getByRole("region", { name: "Decide on the selected suggestions", hidden: true });
        const approve = within(bar).getByRole("button", { name: "Approve 2", hidden: true });
        const reject = within(bar).getByRole("button", { name: "Reject 2…", hidden: true });
        const rowApprove = within(first).getByRole("button", { name: /^Approve:/, hidden: true });
        for (const button of [approve, reject, rowApprove]) {
          expect(button).toBeDisabled();
          fireEvent.click(button);
        }
        fireEvent.keyDown(first, { key: "a" });
        fireEvent.keyDown(first, { key: "r" });
        fireEvent.keyDown(first, { key: "x" });
        expect(posts).toHaveLength(expectedPosts);
        // no dialog of a decision opened on top of the one that is up, and the selection is as it was
        expect(screen.getAllByRole("dialog", { hidden: true })).toHaveLength(1);
        expect(screen.getByText("2 suggestions selected")).toBeInTheDocument();
      };

      const answer = fetchMock.getMockImplementation()!;
      fetchMock.mockImplementation(async (url: string, init?: RequestInit) => {
        if (new URL(url, "http://x").searchParams.get("page") === "2" && url.includes("pageSize=100")) await loadGate.promise;
        return answer(url, init);
      });
      await user.click(await openButton());
      await within(await dialog()).findByText(/^Loading the suggestions/);
      poke(0);
      loadGate.release();
      const review = await dialog();
      await within(review).findByText("1,203 waiting suggestions were found by the filters on screen.");
      poke(0);
      await user.click(within(review).getByRole("button", { name: "Approve 1,203" }));
      await within(review).findByRole("button", { name: "Stop after this batch" });
      // the first batch of the run is the only request there is
      poke(1);
      postGate.release();
      await screen.findByRole("group", { name: "What the decision did" });
      expect(posts).toHaveLength(3);
    });
  });

  describe("the filters of the run", () => {
    test("remembered text, condition, table and asset are in the requests that load the rows, and nothing else narrows them", async () => {
      localStorage.setItem(`${KEY}.q`, JSON.stringify("col"));
      localStorage.setItem(`${KEY}.condition`, JSON.stringify("OK"));
      localStorage.setItem(`${KEY}.table`, JSON.stringify({ id: 11, label: "billing.public.customers" }));
      localStorage.setItem(`${KEY}.asset`, JSON.stringify({ id: 30, label: "billing.public.customers.email" }));
      const { fetchMock, posts } = serve(rows(130));
      const user = userEvent.setup();
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await user.click(await openButton());
      const review = await dialog();
      await within(review).findByText("130 waiting suggestions were found by the filters on screen.");
      const loading = listCalls(fetchMock, 100);
      expect(loading).toHaveLength(2);
      for (const query of loading) {
        expect(Object.fromEntries(query)).toMatchObject({ status: "PENDING", q: "col", condition: "OK", tableId: "11", assetId: "30", sort: "id", pageSize: "100" });
        expect(query.get("kind")).toBeNull();
        expect(query.get("clientId")).toBeNull();
        expect(query.get("databaseId")).toBeNull();
      }
      const chips = within(within(review).getByRole("list", { name: "Filters in force:" })).getAllByRole("listitem");
      expect(chips.map((chip) => chip.textContent)).toEqual([
        expect.stringContaining("Asset or suggested text: col"),
        expect.stringContaining("Check: Ready"),
        expect.stringContaining("Table: billing.public.customers"),
        expect.stringContaining("Asset: billing.public.customers.email"),
      ]);
      expect(posts).toEqual([]);
    });

    test("the line of the graph that the list was opened from is in the requests that load the rows, and in the chips of the dialog", async () => {
      const { fetchMock, posts } = serve(rows(130));
      const user = userEvent.setup();
      renderWithProviders(<Suggestions />, { route: "/suggestions?linkFromId=10&linkToId=11&linkKind=DERIVED_FROM&linkAction=REMOVE" });
      await screen.findByRole("button", { name: "Stop filtering by billing.public.orders" });
      await user.click(await openButton());
      const review = await dialog();
      await within(review).findByText("130 waiting suggestions were found by the filters on screen.");
      for (const query of listCalls(fetchMock, 100)) {
        expect(Object.fromEntries(query)).toMatchObject({ linkFromId: "10", linkToId: "11", linkKind: "DERIVED_FROM", linkAction: "REMOVE" });
      }
      const chips = within(within(review).getByRole("list", { name: "Filters in force:" })).getAllByRole("listitem");
      expect(chips.map((chip) => chip.textContent)).toEqual([
        expect.stringContaining("Link from: billing.public.customers"),
        expect.stringContaining("Link to: billing.public.orders"),
        expect.stringContaining("Link kind: Lineage"),
        expect.stringContaining("Proposes: to remove the link"),
      ]);
      expect(posts).toEqual([]);
    });

    test("while typed text is not applied yet the button is off, so a run is never about the old text; it is on again once the list has caught up", async () => {
      const { fetchMock } = serve(rows(130));
      const user = userEvent.setup();
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      const open = await openButton("Decide all 130 found…");
      await user.click(screen.getByRole("button", { name: /Filters/ }));
      await user.type(screen.getByRole("textbox", { name: "Asset or suggested text" }), "col");
      // the box says "col", the list is still the one of no text
      expect(open).toBeDisabled();
      fireEvent.click(open);
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
      expect(listCalls(fetchMock, 100)).toHaveLength(0);
      await waitFor(() => expect(listCalls(fetchMock, 20).some((query) => query.get("q") === "col")).toBe(true));
      await waitFor(() => expect(open).toBeEnabled());
      await user.click(open);
      await dialog();
      await waitFor(() => expect(listCalls(fetchMock, 100).every((query) => query.get("q") === "col")).toBe(true));
    });
  });

  describe("approving", () => {
    test("sends only the ready ids in batches of 500 one after the other, then one report, and refreshes the lists once", async () => {
      const waiting = rows(1203, (id) => (id % 100 === 0 ? row(id, { condition: "RIVAL" }) : row(id)));
      const { fetchMock, posts } = serve(waiting);
      const user = userEvent.setup();
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await user.click(await openButton());
      const review = await dialog();
      await within(review).findByText("1,203 waiting suggestions were found by the filters on screen.");
      const before = listCalls(fetchMock, 20).length;
      await user.click(within(review).getByRole("button", { name: "Approve 1,191" }));
      const report = await screen.findByRole("group", { name: "What the decision did" });
      expect(posts.map((post) => [post.kind, post.ids.length])).toEqual([["approve", 500], ["approve", 500], ["approve", 191]]);
      expect(posts.flatMap((post) => post.ids).some((id) => id % 100 === 0)).toBe(false);
      expect(new Set(posts.flatMap((post) => post.ids)).size).toBe(1191);
      expect(report).toHaveTextContent("1,191 suggestions approved. The catalog changed on up to 1,191 assets.");
      expect(report).toHaveTextContent("12 suggestions were left as they were:");
      expect(report).toHaveTextContent("It needs a closer look, so it was not sent.");
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
      await waitFor(() => expect(report).toHaveFocus());
      // the page's own list was read again once, after the whole run and not after each batch
      await waitFor(() => expect(listCalls(fetchMock, 20)).toHaveLength(before + 1));
    });

    test("the rows the server leaves are named with its reason; hundreds of them are capped and counted", async () => {
      const skip = Object.fromEntries(Array.from({ length: 70 }, (_, index) => [index + 1, index % 2 ? "RIVAL" : "CHANGED_SINCE"])) as Record<number, SuggestionSkipReason>;
      const { posts } = serve(rows(120), { skip });
      const user = userEvent.setup();
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await user.click(await openButton());
      await user.click(within(await dialog()).getByRole("button", { name: "Approve 120" }));
      const report = await screen.findByRole("group", { name: "What the decision did" });
      expect(posts).toHaveLength(1);
      expect(report).toHaveTextContent("50 suggestions approved. The catalog changed on 50 assets.");
      expect(report).toHaveTextContent("70 suggestions were left as they were:");
      expect(within(report).getAllByRole("listitem")).toHaveLength(50);
      expect(report).toHaveTextContent("and 20 more.");
      expect(report).toHaveTextContent("What it would replace changed after the agent suggested it.");
      expect(report).toHaveTextContent("Another key suggests something different about the same thing.");
    });

    test("shows the progress, and Stop ends the run before the next batch: what was sent is done, the rest waits", async () => {
      const held = gate();
      const { posts } = serve(rows(1203), { answer: (call, posted) => (call === 1 ? held.promise.then(() => ok(posted.ids.length)) : undefined) });
      const user = userEvent.setup();
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await user.click(await openButton());
      await user.click(within(await dialog()).getByRole("button", { name: "Approve 1,203" }));
      const running = await dialog();
      expect(running).toHaveTextContent("Approving, batch after batch");
      expect(within(running).getByRole("status")).toHaveTextContent("Batch 1 of 3: 0 of 1,203 handled so far.");
      expect(within(running).queryByRole("button", { name: "Cancel" })).not.toBeInTheDocument();
      const stop = within(running).getByRole("button", { name: "Stop after this batch" });
      // the page behind a run does not take a second one
      expect(screen.getByRole("button", { name: /^Decide all .* found…$/, hidden: true })).toBeDisabled();
      await user.click(stop);
      expect(within(running).getByRole("button", { name: "Stopping after this batch…" })).toBeDisabled();
      held.release();
      const report = await screen.findByRole("group", { name: "What the decision did" });
      expect(posts).toHaveLength(1);
      expect(report).toHaveTextContent("500 suggestions approved.");
      expect(report).toHaveTextContent("Stopped on request. 703 suggestions were not sent and still wait.");
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    });

    test("a batch that fails ends the run: how many were decided before it, the rest waits", async () => {
      const { posts, fetchMock } = serve(rows(1203), { answer: (call) => (call === 2 ? jsonResponse(500, { title: "Boom", status: 500 }) : undefined) });
      const user = userEvent.setup();
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await user.click(await openButton());
      const review = await dialog();
      await within(review).findByText("1,203 waiting suggestions were found by the filters on screen.");
      const before = listCalls(fetchMock, 20).length;
      await user.click(within(review).getByRole("button", { name: "Approve 1,203" }));
      const report = await screen.findByRole("group", { name: "What the decision did" });
      expect(posts).toHaveLength(2);
      expect(report).toHaveTextContent("500 suggestions approved.");
      // 203 rows were in batches that were never sent: they certainly wait. The 500 of the request that failed may have been decided.
      expect(report).toHaveTextContent("A request failed, so the run stopped.");
      expect(report).toHaveTextContent("203 suggestions were never sent and still wait.");
      expect(report).toHaveTextContent("500 were in the request that failed and may or may not have been decided: the list shows what is left.");
      expect(report).not.toHaveTextContent("703 suggestions");
      expect(report).toHaveTextContent("Save failed (500)");
      await waitFor(() => expect(listCalls(fetchMock, 20)).toHaveLength(before + 1));
      // the server did not decide the failed batch here, so the list shows 703 waiting: the truth, whatever the report could not know
      expect(await openButton("Decide all 703 found…")).toBeInTheDocument();
    });

    test("a batch refused for a busy database decided nothing, so its rows count among those that still wait", async () => {
      const busy = () => jsonResponse(409, { type: "urn:hypatia:database-busy", status: 409, databases: ["billing"] });
      const { posts } = serve(rows(1203), { answer: (call) => (call === 2 ? busy() : undefined) });
      const user = userEvent.setup();
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await user.click(await openButton());
      const review = await dialog();
      await within(review).findByText("1,203 waiting suggestions were found by the filters on screen.");
      await user.click(within(review).getByRole("button", { name: "Approve 1,203" }));
      const report = await screen.findByRole("group", { name: "What the decision did" });
      expect(posts).toHaveLength(2);
      expect(report).toHaveTextContent("500 suggestions approved.");
      expect(report).toHaveTextContent("The database “billing” is being imported or changed, so this request changed nothing. Try again shortly.");
      expect(report).toHaveTextContent("703 suggestions were not decided and still wait.");
      expect(report).not.toHaveTextContent("may or may not");
    });

    test("leaving the page stops the run before the next batch", async () => {
      const held = gate();
      const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
      const { posts } = serve(rows(1203), { answer: (call, posted) => (call === 1 ? held.promise.then(() => ok(posted.ids.length)) : undefined) });
      const user = userEvent.setup();
      const view = renderWithProviders(<Suggestions />, { route: "/suggestions", queryClient });
      await user.click(await openButton());
      await user.click(within(await dialog()).getByRole("button", { name: "Approve 1,203" }));
      await within(await dialog()).findByRole("button", { name: "Stop after this batch" });
      const invalidate = vi.spyOn(queryClient, "invalidateQueries");
      view.unmount();
      held.release();
      // the run ends with its one refresh of the caches, after the loop: by then it has or has not asked for a second batch
      await waitFor(() => expect(invalidate).toHaveBeenCalled());
      expect(posts).toHaveLength(1);
    });

    test("after the last batch is answered there is no Stop: the dialog says the lists are being refreshed and keeps the focus", async () => {
      const refresh = gate();
      const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
      serve(rows(700));
      const user = userEvent.setup();
      renderWithProviders(<Suggestions />, { route: "/suggestions", queryClient });
      await user.click(await openButton());
      const review = await dialog();
      await within(review).findByText("700 waiting suggestions were found by the filters on screen.");
      vi.spyOn(queryClient, "invalidateQueries").mockImplementation(() => refresh.promise);
      await user.click(within(review).getByRole("button", { name: "Approve 700" }));
      expect(await within(review).findByText("Handled 700 of 700. The lists are being refreshed…")).toBeInTheDocument();
      expect(within(review).queryByRole("button", { name: /^Stop/ })).not.toBeInTheDocument();
      expect(review).toContainElement(document.activeElement as HTMLElement);
      // the report is already made; the dialog goes when the refresh is over
      expect(screen.getByRole("group", { name: "What the decision did", hidden: true })).toHaveTextContent("700 suggestions approved.");
      refresh.release();
      await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
      await waitFor(() => expect(screen.getByRole("group", { name: "What the decision did" })).toHaveFocus());
    });
  });

  describe("rejecting", () => {
    test("takes the optional one-line reason, names the keys, and sends it with every batch", async () => {
      const { posts } = serve(rows(520, (id) => row(id, { client: { id: id % 2 ? 7 : 8, name: id % 2 ? "profiler" : "docs-agent", revoked: false } })));
      const user = userEvent.setup();
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await user.click(await openButton());
      const review = await dialog();
      await user.click(await within(review).findByRole("button", { name: "Reject all 520…" }));
      const reason = await within(review).findByRole("textbox", { name: "Reason (optional)" });
      expect(reason).toHaveFocus();
      expect(review).toHaveTextContent("profiler");
      expect(review).toHaveTextContent("docs-agent");
      await user.type(reason, "  Out of date  ");
      await user.click(within(review).getByRole("button", { name: "Reject 520" }));
      const report = await screen.findByRole("group", { name: "What the decision did" });
      expect(posts.map((post) => [post.kind, post.ids.length, post.reason])).toEqual([
        ["reject", 500, "Out of date"],
        ["reject", 20, "Out of date"],
      ]);
      expect(report).toHaveTextContent("520 suggestions rejected.");
    });

    test("every row is rejected, whatever its condition, and no reason is sent as null", async () => {
      const { posts } = serve(rows(40, (id) => row(id, { condition: "RIVAL" })));
      const user = userEvent.setup();
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await user.click(await openButton());
      const review = await dialog();
      await user.click(await within(review).findByRole("button", { name: "Reject all 40…" }));
      await user.click(within(review).getByRole("button", { name: "Reject 40" }));
      await screen.findByRole("group", { name: "What the decision did" });
      expect(posts).toHaveLength(1);
      expect(posts[0].ids).toHaveLength(40);
      expect(posts[0].reason).toBeNull();
    });

    test("a reason the server refuses is shown at the field, nothing is decided, and the dialog stays for another try", async () => {
      const { posts } = serve(rows(40), {
        answer: (call) => (call === 1 ? jsonResponse(400, { title: "Invalid", status: 400, detail: "The reason holds U+202E at position 3." }) : undefined),
      });
      const user = userEvent.setup();
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await user.click(await openButton());
      const review = await dialog();
      await user.click(await within(review).findByRole("button", { name: "Reject all 40…" }));
      await user.type(within(review).getByRole("textbox", { name: "Reason (optional)" }), "bad");
      await user.click(within(review).getByRole("button", { name: "Reject 40" }));
      expect(await within(review).findByText("The reason holds U+202E at position 3.")).toBeInTheDocument();
      expect(screen.queryByRole("group", { name: "What the decision did" })).not.toBeInTheDocument();
      await user.type(within(review).getByRole("textbox", { name: "Reason (optional)" }), "x");
      expect(within(review).queryByText("The reason holds U+202E at position 3.")).not.toBeInTheDocument();
      await user.click(within(review).getByRole("button", { name: "Reject 40" }));
      await screen.findByRole("group", { name: "What the decision did" });
      expect(posts.map((post) => post.reason)).toEqual(["bad", "badx"]);
    });

    test("Back returns to what was found without deciding", async () => {
      const { posts } = serve(rows(40));
      const user = userEvent.setup();
      renderWithProviders(<Suggestions />, { route: "/suggestions" });
      await user.click(await openButton());
      const review = await dialog();
      await user.click(await within(review).findByRole("button", { name: "Reject all 40…" }));
      await user.click(within(review).getByRole("button", { name: "Back" }));
      expect(within(review).getByRole("button", { name: "Approve 40" })).toBeInTheDocument();
      expect(posts).toEqual([]);
    });
  });
});
