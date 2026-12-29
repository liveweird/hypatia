import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import { QueryClient } from "@tanstack/react-query";
import AssetSuggestionsCard from "./AssetSuggestionsCard";
import type { Suggestion } from "../api/suggestions";
import { column, ownerRef, page, ref } from "../test/assetFixtures";
import { classificationRef } from "../test/databaseFixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { renderWithProviders } from "../test/render";
import { suggestion } from "../test/suggestionFixtures";

const subject = column({ id: 30, name: "email", path: "billing.public.customers.email", tableId: 11, tableName: "customers" });
const mine = suggestion({ id: 1 });
const rival = suggestion({ id: 2, text: "E-mail address used to log in.", client: { id: 8, name: "docs-agent", revoked: false }, condition: "RIVAL" });

function setup(items: Suggestion[], extra: MockRoute[] = [], total = items.length) {
  let rows = [...items];
  const fetchMock = mockFetch([
    ...extra,
    { method: "POST", match: "/api/v1/suggestions/approve", respond: (_url, init) => {
      const ids = (JSON.parse(String(init?.body)) as { ids: number[] }).ids;
      rows = rows.filter((row) => !ids.includes(row.id));
      return jsonResponse(200, { decided: ids.length, changed: ids.length, skipped: [] });
    } },
    { method: "POST", match: "/api/v1/suggestions/reject", respond: (_url, init) => {
      const ids = (JSON.parse(String(init?.body)) as { ids: number[] }).ids;
      rows = rows.filter((row) => !ids.includes(row.id));
      return jsonResponse(200, { decided: ids.length, changed: 0, skipped: [] });
    } },
    { match: "/api/v1/suggestions", respond: () => jsonResponse(200, page(rows, rows.length === items.length ? total : rows.length)) },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}
/** Long enough for an answer that is already on its way to have been handled. */
const settle = () => new Promise((resolve) => setTimeout(resolve, 30));
const urls = (fetchMock: ReturnType<typeof setup>) => fetchMock.mock.calls.map(([url]) => String(url));

describe("AssetSuggestionsCard", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("an owner is shown as from one to the other, none in words, names and contacts as plain text", async () => {
    const suggested = suggestion({
      id: 5,
      kind: "OWNER",
      action: "SET",
      text: null,
      owner: ownerRef({ name: "<i>Data platform</i>", contact: "#data" }),
      current: { text: null, origin: null, owner: ownerRef({ id: 9, name: "Payments squad" }), transformation: null, toadieOwner: null },
    });
    const taking = suggestion({ id: 6, kind: "OWNER", action: "CLEAR", text: null, owner: null, current: { text: null, origin: null, owner: ownerRef(), transformation: null, toadieOwner: null } });
    const adding = suggestion({ id: 7, kind: "OWNER", action: "SET", text: null, owner: ownerRef({ id: 4, name: "Core" }), current: { text: null, origin: null, owner: null, transformation: null, toadieOwner: null } });
    setup([suggested, taking, adding]);
    renderWithProviders(<AssetSuggestionsCard asset={subject} />);
    expect(await screen.findByText("From Payments squad to <i>Data platform</i>")).toBeInTheDocument();
    expect(screen.getByText("#data")).toBeInTheDocument();
    expect(screen.getByText("From Payments squad to none of its own")).toBeInTheDocument();
    expect(screen.getByText("From none of its own to Core")).toBeInTheDocument();
    expect(screen.getAllByText("Set the owner").length).toBeGreaterThan(0);
  });

  test("a suggested owner other than Toadie's says that the asset would wait for a decision; Toadie's own says nothing", async () => {
    const toadie = ownerRef({ id: 4, key: "data", name: "Data platform" });
    const current = { text: null, origin: null, owner: null, transformation: null, toadieOwner: toadie };
    const differing = suggestion({ id: 5, kind: "OWNER", action: "SET", text: null, owner: ownerRef({ name: "Core" }), current });
    const agreeing = suggestion({ id: 6, kind: "OWNER", action: "SET", text: null, owner: toadie, current });
    setup([differing, agreeing]);
    renderWithProviders(<AssetSuggestionsCard asset={subject} />);
    expect(await screen.findByText("From none of its own to Core")).toBeInTheDocument();
    expect(screen.getByText(/^Toadie names Data platform for this asset, so once this is approved/)).toBeInTheDocument();
    expect(screen.getAllByText(/^Toadie names /)).toHaveLength(1);
  });

  test("a correction shows its ends from either end, and only what would differ", async () => {
    const source = ref({ id: 30, name: "email", path: "billing.public.customers.email" });
    const target = ref({ id: 50, name: "login", path: "billing.public.users.login" });
    const row = {
      kind: "LINK" as const,
      action: "CHANGE" as const,
      linkKind: "DERIVED_FROM" as const,
      linkId: 3,
      asset: source,
      target,
      text: "Lower case.",
      transformation: "TRANSFORMED" as const,
      current: { text: "Lower case.", origin: null, owner: null, transformation: "COPY" as const, toadieOwner: null },
    };
    setup([suggestion({ id: 4, ...row })]);
    const { unmount } = renderWithProviders(<AssetSuggestionsCard asset={subject} />);
    expect(await screen.findByText("What happens to the data: from Copied as is to Transformed")).toBeInTheDocument();
    expect(screen.getByText("Derives from")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: /users\. login$/ })).toBeInTheDocument();
    expect(screen.queryByText("Note:")).not.toBeInTheDocument();
    unmount();
    renderWithProviders(<AssetSuggestionsCard asset={column({ id: 50, name: "login", path: "billing.public.users.login" })} />);
    expect(await screen.findByRole("link", { name: /customers\. email$/ })).toBeInTheDocument();
    expect(screen.getByText("Feeds")).toBeInTheDocument();
  });

  test("a suggestion of a key that was narrowed since says so beside the key, a revoked one only that it is revoked", async () => {
    const gone = suggestion({ id: 3, client: { id: 9, name: "old-agent", revoked: true } });
    setup([suggestion({ id: 1, keyNarrowed: true }), rival, gone]);
    renderWithProviders(<AssetSuggestionsCard asset={subject} />);
    const [narrowed, untouched, revoked] = await screen.findAllByRole("listitem");
    const badge = within(narrowed!).getByText("Key narrowed since").closest("[aria-describedby]");
    expect(badge).toHaveAccessibleDescription(/an administrator has narrowed its access since/);
    expect(within(narrowed!).queryByText("Revoked key")).not.toBeInTheDocument();
    expect(within(untouched!).queryByText("Key narrowed since")).not.toBeInTheDocument();
    expect(within(revoked!).getByText("Revoked key")).toBeInTheDocument();
    expect(within(revoked!).queryByText("Key narrowed since")).not.toBeInTheDocument();
  });

  test("asks for what waits about this asset, at most 20, and shows each suggestion with its key, age and condition", async () => {
    const fetchMock = setup([mine, rival]);
    renderWithProviders(<AssetSuggestionsCard asset={subject} />);
    expect(await screen.findByRole("heading", { level: 3, name: "Suggestions" })).toBeInTheDocument();
    const params = new URL(urls(fetchMock).find((url) => url.startsWith("/api/v1/suggestions?")) ?? "", "http://x").searchParams;
    expect(params.get("assetId")).toBe("30");
    expect(params.get("status")).toBe("PENDING");
    expect(params.get("pageSize")).toBe("20");
    expect(params.get("sort")).toBe("path");
    expect(screen.getByText("2 waiting for a decision")).toBeInTheDocument();
    const items = screen.getAllByRole("listitem");
    expect(items).toHaveLength(2);
    expect(within(items[0]).getByText("The address invoices are sent to.")).toBeInTheDocument();
    expect(within(items[0]).getByText("profiler")).toBeInTheDocument();
    expect(within(items[0]).getByText("3 days ago")).toBeInTheDocument();
    expect(within(items[1]).getByText("docs-agent")).toBeInTheDocument();
    expect(within(items[1]).getByText("Disputed")).toBeInTheDocument();
    // A ready one is approved with a button, one that has a rival only anyway.
    expect(within(items[0]).queryByRole("button", { name: /^Approve: / })).toBeInTheDocument();
    expect(within(items[1]).queryByRole("button", { name: /^Approve: / })).not.toBeInTheDocument();
    expect(within(items[1]).getByRole("button", { name: /^Approve anyway/ })).toBeInTheDocument();
  });

  test("says nothing when nothing waits, when the asset is gone from its database, and when the request fails", async () => {
    setup([]);
    const empty = renderWithProviders(<AssetSuggestionsCard asset={subject} />);
    await waitFor(() => expect(vi.mocked(fetch)).toHaveBeenCalled());
    await settle();
    expect(screen.queryByRole("heading", { name: "Suggestions" })).not.toBeInTheDocument();
    empty.unmount();

    const removed = setup([mine]);
    const gone = renderWithProviders(<AssetSuggestionsCard asset={column({ state: "REMOVED" })} />);
    expect(screen.queryByRole("heading", { name: "Suggestions" })).not.toBeInTheDocument();
    expect(removed).not.toHaveBeenCalled();
    gone.unmount();

    vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/suggestions", respond: { status: 500, body: { title: "Boom" } } }]));
    renderWithProviders(<AssetSuggestionsCard asset={subject} />);
    await waitFor(() => expect(vi.mocked(fetch)).toHaveBeenCalled());
    await settle();
    expect(screen.queryByRole("heading", { name: "Suggestions" })).not.toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("a link that ends here reads from here, and says where it starts", async () => {
    const incoming = suggestion({
      id: 3,
      kind: "LINK",
      action: "ADD",
      linkKind: "REFERENCES",
      text: "Guessed from the names.",
      asset: ref({ id: 50, name: "customer_id", path: "billing.public.orders.customer_id" }),
      target: ref({ id: 30, name: "email", path: "billing.public.customers.email" }),
      suggestedPath: "billing.public.orders.customer_id",
    });
    const outgoing = suggestion({
      id: 4,
      kind: "LINK",
      action: "ADD",
      linkKind: "REFERENCES",
      text: null,
      asset: ref({ id: 30 }),
      target: ref({ id: 60, name: "id", path: "billing.public.orders.id" }),
    });
    setup([incoming, outgoing]);
    renderWithProviders(<AssetSuggestionsCard asset={subject} />);
    const items = await screen.findAllByRole("listitem");
    expect(within(items[0]).getByText("Referenced by")).toBeInTheDocument();
    expect(items[0].querySelector("a[href='/assets/50']")).toHaveTextContent("billing.public.orders.customer_id");
    expect(within(items[1]).getByText("References")).toBeInTheDocument();
    expect(items[1].querySelector("a[href='/assets/60']")).toHaveTextContent("billing.public.orders.id");
  });

  test("approving says what happened, refreshes the asset with its links, history and counts, and the report has the focus", async () => {
    const user = userEvent.setup();
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const fetchMock = setup([mine]);
    const invalidated = vi.spyOn(queryClient, "invalidateQueries");
    renderWithProviders(<AssetSuggestionsCard asset={subject} />, { queryClient });
    await user.click(await screen.findByRole("button", { name: /^Approve: Set the description/ }));
    const report = await screen.findByRole("group", { name: "What the decision did" });
    expect(report).toHaveTextContent("1 suggestion approved. The catalog changed on 1 asset.");
    expect(report).toHaveFocus();
    const prefixes = invalidated.mock.calls.map(([filters]) => (filters?.queryKey as string[])[0]);
    expect(prefixes).toEqual(expect.arrayContaining(["suggestions", "assets", "graph", "overview"]));
    expect(urls(fetchMock).filter((url) => url.startsWith("/api/v1/suggestions?")).length).toBeGreaterThan(1);
    // The card stays while it says what was done, and goes with the report.
    expect(screen.queryByRole("listitem")).not.toBeInTheDocument();
    await user.click(within(report).getByRole("button", { name: "Dismiss" }));
    await waitFor(() => expect(screen.queryByRole("heading", { name: "Suggestions" })).not.toBeInTheDocument());
  });

  test("a decision that fails is told in the card, with what was sent untouched", async () => {
    const user = userEvent.setup();
    setup([mine], [{ method: "POST", match: "/api/v1/suggestions/approve", respond: { status: 500, body: { title: "Boom" } } }]);
    renderWithProviders(<AssetSuggestionsCard asset={subject} />);
    await user.click(await screen.findByRole("button", { name: /^Approve: Set the description/ }));
    const alert = await screen.findByText("Nothing was decided");
    expect(alert.closest('[role="alert"]')).toHaveTextContent("Try again.");
    expect(screen.getByText("The address invoices are sent to.")).toBeInTheDocument();
  });

  test("rejecting asks for a reason in the same dialog as the page and returns the focus to the card", async () => {
    const user = userEvent.setup();
    const fetchMock = setup([mine, rival]);
    renderWithProviders(<AssetSuggestionsCard asset={subject} />);
    const first = (await screen.findAllByRole("listitem"))[0];
    await user.click(within(first).getByRole("button", { name: /^Reject: / }));
    const dialog = await screen.findByRole("dialog");
    await user.type(within(dialog).getByRole("textbox"), "Not our wording");
    await user.click(within(dialog).getByRole("button", { name: "Reject 1" }));
    await screen.findByRole("group", { name: "What the decision did" });
    const call = fetchMock.mock.calls.find(([url]) => String(url) === "/api/v1/suggestions/reject");
    expect(JSON.parse(String(call?.[1]?.body))).toEqual({ ids: [1], reason: "Not our wording" });
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    await waitFor(() => expect(screen.getByRole("group", { name: "What the decision did" })).toHaveFocus());
  });

  test("more than 20 say so, and lead to the list narrowed to this very asset, whatever is remembered there left alone", async () => {
    const user = userEvent.setup();
    localStorage.setItem("hypatia.viewSettings.suggestions.filter.q", JSON.stringify("old"));
    localStorage.setItem("hypatia.viewSettings.suggestions.filter.status", JSON.stringify("APPROVED"));
    localStorage.setItem("hypatia.viewSettings.suggestions.filter.table", JSON.stringify({ id: 99, label: "other.table" }));
    setup([mine], [], 41);
    renderWithProviders(<AssetSuggestionsCard asset={subject} />);
    expect(await screen.findByText("Showing 1 of 41.")).toBeInTheDocument();
    const review = screen.getByRole("link", { name: "Review all of them on the Suggestions page" });
    // The id only, in an address: the list shows exactly this (every other filter is its default there) and a click writes nothing.
    expect(review).toHaveAttribute("href", "/suggestions?assetId=30");
    await user.click(review);
    expect(localStorage.getItem("hypatia.viewSettings.suggestions.filter.q")).toBe(JSON.stringify("old"));
    expect(localStorage.getItem("hypatia.viewSettings.suggestions.filter.asset")).toBeNull();
  });

  test("exactly 20 are all there is: nothing about more, and no link; 21 say so", async () => {
    const twenty = Array.from({ length: 20 }, (_, index) => suggestion({ id: 100 + index }));
    setup(twenty);
    const all = renderWithProviders(<AssetSuggestionsCard asset={subject} />);
    expect(await screen.findAllByRole("listitem")).toHaveLength(20);
    expect(screen.queryByText(/^Showing/)).not.toBeInTheDocument();
    expect(screen.queryByRole("link", { name: /Review all/ })).not.toBeInTheDocument();
    all.unmount();
    setup(twenty, [], 21);
    renderWithProviders(<AssetSuggestionsCard asset={subject} />);
    expect(await screen.findByText("Showing 20 of 21.")).toBeInTheDocument();
  });

  test("a rejection that fails is told in its dialog and not a second time in the card", async () => {
    const user = userEvent.setup();
    setup([mine], [{ method: "POST", match: "/api/v1/suggestions/reject", respond: { status: 500, body: { title: "Boom" } } }]);
    renderWithProviders(<AssetSuggestionsCard asset={subject} />);
    await user.click(await screen.findByRole("button", { name: /^Reject: / }));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Reject 1" }));
    expect(await within(dialog).findByText("Nothing was decided")).toBeInTheDocument();
    expect(screen.getAllByText("Nothing was decided")).toHaveLength(1);
  });

  test("approving anyway reads what is there now in the page's own dialog, and closing it gives the focus back", async () => {
    const user = userEvent.setup();
    setup([mine, rival], [{ match: "/api/v1/assets/30", respond: { status: 200, body: { asset: subject, keys: [], linkCounts: {} } } }]);
    renderWithProviders(<AssetSuggestionsCard asset={subject} />);
    const button = await screen.findByRole("button", { name: /^Approve anyway: Set the description, customers\.email/ });
    await user.click(button);
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByRole("heading", { name: "Approve anyway" })).toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    await waitFor(() => expect(button).toHaveFocus());
  });

  test("a classification that is suggested is shown in the card, never as a badge of the asset", async () => {
    setup([suggestion({ id: 5, kind: "CLASSIFICATION", action: "ADD", text: null, classification: classificationRef() })]);
    renderWithProviders(<AssetSuggestionsCard asset={subject} />);
    expect(await screen.findByText("Add the classification")).toBeInTheDocument();
    expect(screen.getByText("GDPR")).toBeInTheDocument();
  });
});
