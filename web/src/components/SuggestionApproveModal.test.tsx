import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import { QueryClient } from "@tanstack/react-query";
import SuggestionApproveModal from "./SuggestionApproveModal";
import type { Link } from "../api/assets";
import type { Suggestion, SuggestionCondition } from "../api/suggestions";
import { asset, link, ownerEntry, ownerRef, page, ref, toadieReference } from "../test/assetFixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { renderWithProviders } from "../test/render";
import { referenceSuggestion, suggestedReference, suggestion } from "../test/suggestionFixtures";

// The dialog of "Approve anyway" and "Edit and approve" by itself. The page's tests (SuggestionsDecisions.test.tsx) go through it for
// the one path that matters most (force with the revision of a fresh read, the revision conflict and Look again, the text edit); this
// file holds the rest: every kind of refusal, a read that fails, a suggestion that does not wait any more, what is sent, and when.

const approvedOk = () => new Response(null, { status: 204 });
const problem = (status: number, type?: string, detail?: string) => jsonResponse(status, { type, title: "Problem", status, detail });

type Setup = {
  /** What the list of what waits on the asset says now; default the row itself, still waiting. */
  waiting?: Suggestion[];
  /** The asset as it is now. */
  revision?: number;
  links?: Link[];
  /** The references to Toadie of the asset, its own and those above it. */
  references?: ReturnType<typeof toadieReference>[];
  approve?: MockRoute["respond"];
  /** Replaces the route that reads the asset, e.g. to fail it. */
  readAsset?: MockRoute["respond"];
};

function serve(row: Suggestion, { waiting = [row], revision = 9, links = [], references = [], approve = approvedOk, readAsset }: Setup = {}) {
  const fetchMock = mockFetch([
    { method: "POST", match: /\/api\/v1\/suggestions\/\d+\/approve$/, respond: approve },
    { match: "/api/v1/owners", respond: () => jsonResponse(200, { items: [ownerEntry(), ownerEntry({ id: 4, key: "data", name: "Data platform" })] }) },
    { match: "/api/v1/suggestions", respond: () => jsonResponse(200, page(waiting)) },
    { match: /\/api\/v1\/assets\/\d+\/links$/, respond: () => jsonResponse(200, { items: links, total: links.length }) },
    { match: /\/api\/v1\/assets\/\d+\/toadie-references$/, respond: () => jsonResponse(200, { items: references }) },
    {
      match: /\/api\/v1\/assets\/\d+$/,
      respond:
        readAsset ??
        (() =>
          jsonResponse(200, {
            asset: asset({ id: row.asset.id, kind: "COLUMN", name: "email", revision, description: "What a person typed." }),
            keys: [],
            linkCounts: { incoming: 0, outgoing: 0 },
          })),
    },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}

/** What the suggestion says a corrected link says now. */
const says = (text: string | null, transformation: Suggestion["transformation"]) => ({ text, origin: null, owner: null, transformation, toadieOwner: null });

/** The bodies sent to approve the suggestion. */
const sentBodies = (fetchMock: ReturnType<typeof serve>) =>
  fetchMock.mock.calls
    .filter(([url, init]) => init?.method === "POST" && /\/suggestions\/\d+\/approve$/.test(url))
    .map(([, init]) => JSON.parse(String(init?.body)) as Record<string, unknown>);

function open(row: Suggestion, mode: "force" | "edit", queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })) {
  const onClose = vi.fn();
  renderWithProviders(<SuggestionApproveModal suggestion={row} mode={mode} onClose={onClose} />, { queryClient });
  return { onClose, queryClient, user: userEvent.setup() };
}

const dialogOf = async (name: string) => screen.findByRole("dialog", { name });

beforeEach(() => {
  localStorage.setItem("hypatia.auth.token", "fake-token");
});
afterEach(() => {
  vi.unstubAllGlobals();
  localStorage.clear();
});

describe("what is sent", () => {
  test("a suggestion that is ready is approved with the revision of the fresh read, and nothing else", async () => {
    const fetchMock = serve(suggestion({ id: 1 }), { revision: 12 });
    const { user, onClose } = open(suggestion({ id: 1 }), "edit");
    const dialog = await dialogOf("Edit and approve");
    await within(dialog).findByText("What a person typed.");
    await user.click(within(dialog).getByRole("button", { name: "Approve" }));
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(sentBodies(fetchMock)).toEqual([{ revision: 12 }]);
  });

  test.each<SuggestionCondition>(["CHANGED_SINCE", "REJECTED_BEFORE", "RIVAL", "ASSET_REMOVED"])(
    "a %s suggestion is approved with force, and the button says so",
    async (condition) => {
      const row = suggestion({ id: 2, condition });
      const fetchMock = serve(row, { waiting: [row] });
      const { user, onClose } = open(row, "force");
      const dialog = await dialogOf("Approve anyway");
      await user.click(await within(dialog).findByRole("button", { name: "Approve anyway" }));
      await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
      expect(sentBodies(fetchMock)).toEqual([{ revision: 9, force: true, conditionStamp: "stamp-1" }]);
    },
  );

  test("the condition is the one of the fresh read, not the one the list had", async () => {
    // The list said it was ready; asked again it has been changed since.
    const stale = suggestion({ id: 3, condition: "OK" });
    const fetchMock = serve(stale, { waiting: [{ ...stale, condition: "CHANGED_SINCE" }] });
    const { user, onClose } = open(stale, "edit");
    const dialog = await dialogOf("Edit and approve");
    // the notice shows the condition of the fresh read, though the row of the list was ready
    expect((await within(dialog).findAllByText(/Somebody changed this after the agent made its suggestion/)).length).toBeGreaterThan(0);
    await user.click(within(dialog).getByRole("button", { name: "Approve anyway" }));
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(sentBodies(fetchMock)).toEqual([{ revision: 9, force: true, conditionStamp: "stamp-1" }]);
  });

  test("the stamp sent with force is the one of the fresh read, not the one the list had", async () => {
    const stale = suggestion({ id: 3, condition: "CHANGED_SINCE", conditionStamp: "of-the-list" });
    const fetchMock = serve(stale, { waiting: [{ ...stale, conditionStamp: "of-the-read" }] });
    const { user, onClose } = open(stale, "force");
    const dialog = await dialogOf("Approve anyway");
    await user.click(await within(dialog).findByRole("button", { name: "Approve anyway" }));
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(sentBodies(fetchMock)).toEqual([{ revision: 9, force: true, conditionStamp: "of-the-read" }]);
  });

  test.each([
    ["a link to add", suggestion({ id: 3, kind: "LINK", action: "ADD", text: null, linkKind: "REFERENCES", target: ref({ id: 50 }) })],
    ["a reference", referenceSuggestion({ id: 3 })],
  ])("of %s, the suggestion is read before the asset and what else is shown beside it", async (_, row) => {
    let answer = () => {};
    const listed = new Promise<void>((resolve) => {
      answer = resolve;
    });
    const fetchMock = serve(row);
    const served = fetchMock.getMockImplementation()!;
    fetchMock.mockImplementation(async (url, init) => {
      if (url.split("?")[0] === "/api/v1/suggestions") await listed;
      return served(url, init);
    });
    open(row, "force");
    const dialog = await dialogOf("Approve anyway");
    const read = () => fetchMock.mock.calls.map(([url]) => url.split("?")[0]).filter((path) => path.startsWith("/api/v1/assets/"));
    await waitFor(() => expect(fetchMock.mock.calls.some(([url]) => url.startsWith("/api/v1/suggestions?"))).toBe(true));
    expect(read()).toEqual([]);
    answer();
    await within(dialog).findByText("What is there now (read just now)");
    expect(read()).toHaveLength(2);
  });

  test("after what stands in the way changed, Look again reads it anew and sends the new stamp", async () => {
    const row = suggestion({ id: 3, condition: "CHANGED_SINCE" });
    const waiting = [row];
    let refuse = true;
    const fetchMock = serve(row, {
      waiting,
      approve: () => (refuse ? problem(409, "urn:hypatia:suggestion-condition-changed") : approvedOk()),
    });
    const { user, onClose } = open(row, "force");
    const dialog = await dialogOf("Approve anyway");
    await within(dialog).findByText("What a person typed.");
    waiting[0] = { ...row, conditionStamp: "stamp-2", earlierRejection: { reason: "Not this.", rejectedAt: Date.now(), rejectedByName: "Ada" }, condition: "REJECTED_BEFORE" };
    await user.click(within(dialog).getByRole("button", { name: "Approve anyway" }));
    expect(await within(dialog).findByText(/What stands in the way of this suggestion changed after you opened this/)).toBeInTheDocument();
    expect(within(dialog).getByRole("button", { name: "Approve anyway" })).toBeDisabled();
    refuse = false;
    await user.click(within(dialog).getByRole("button", { name: "Look again" }));
    expect(await within(dialog).findByText(/Not this\./)).toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: "Approve anyway" }));
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(sentBodies(fetchMock).map((body) => body.conditionStamp)).toEqual(["stamp-1", "stamp-2"]);
  });

  test("an agent's value that is already so is approved as it is, without force", async () => {
    const row = suggestion({ id: 4, condition: "ALREADY_SO" });
    const plain = serve(row);
    const first = open(row, "edit");
    const dialog = await dialogOf("Edit and approve");
    expect((await within(dialog).findAllByText(/The catalog already says this/)).length).toBeGreaterThan(0);
    await first.user.click(within(dialog).getByRole("button", { name: "Approve" }));
    await waitFor(() => expect(first.onClose).toHaveBeenCalledTimes(1));
    expect(sentBodies(plain)).toEqual([{ revision: 9 }]);
  });

  test("an edit over a value that is already so is sent with force", async () => {
    const row = suggestion({ id: 5, condition: "ALREADY_SO" });
    const fetchMock = serve(row);
    const { user, onClose } = open(row, "edit");
    const dialog = await dialogOf("Edit and approve");
    const field = await within(dialog).findByRole("textbox", { name: /What would replace it/ });
    await user.clear(field);
    await user.type(field, "Another text.");
    await user.click(within(dialog).getByRole("button", { name: "Approve anyway" }));
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(sentBodies(fetchMock)).toEqual([{ text: "Another text.", revision: 9, force: true, conditionStamp: "stamp-1" }]);
  });

  test("only the origin is sent when an origin is changed", async () => {
    const row = suggestion({ id: 6, kind: "ORIGIN", text: null, origin: "CALCULATED" });
    const fetchMock = serve(row);
    const { user, onClose } = open(row, "edit");
    const dialog = await dialogOf("Edit and approve");
    const select = await within(dialog).findByDisplayValue("Calculated");
    await user.click(select);
    await user.click(await screen.findByRole("option", { name: "Copied" }));
    await user.click(within(dialog).getByRole("button", { name: "Approve" }));
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(sentBodies(fetchMock)).toEqual([{ origin: "COPIED", revision: 9 }]);
  });

  test("the transformation of a derived link is sent when it is changed, and the link as it is now is shown", async () => {
    const target = ref({ id: 50, kind: "COLUMN", name: "total", path: "billing.public.orders.total" });
    const row = suggestion({
      id: 7,
      kind: "LINK",
      action: "ADD",
      text: null,
      linkKind: "DERIVED_FROM",
      target,
      transformation: "COPY",
    });
    const fetchMock = serve(row, { links: [link({ kind: "DERIVED_FROM", target, transformation: "AGGREGATED" })] });
    const { user, onClose } = open(row, "edit");
    const dialog = await dialogOf("Edit and approve");
    expect(await within(dialog).findByText(/The link exists\. Aggregated/)).toBeInTheDocument();
    const select = within(dialog).getByDisplayValue("Copied as is");
    await user.click(select);
    await user.click(await screen.findByRole("option", { name: "Transformed" }));
    await user.click(within(dialog).getByRole("button", { name: "Approve" }));
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(sentBodies(fetchMock)).toEqual([{ transformation: "TRANSFORMED", revision: 9 }]);
  });

  test("a correction of a link is worded as one, never as a removal, and takes another transformation", async () => {
    const target = ref({ id: 50, kind: "COLUMN", name: "total", path: "billing.public.orders.total" });
    const row = suggestion({
      id: 9,
      kind: "LINK",
      action: "CHANGE",
      text: "Summed per customer.",
      linkKind: "DERIVED_FROM",
      linkId: 3,
      target,
      transformation: "COPY",
      current: says("As it says today.", "AGGREGATED"),
    });
    const fetchMock = serve(row);
    const { user, onClose } = open(row, "edit");
    const dialog = await dialogOf("Edit and approve");
    expect(await within(dialog).findByText("As it says today.")).toBeInTheDocument();
    // the source's list of links ends at 1,000: a correction is never looked for there
    expect(fetchMock.mock.calls.filter(([url]) => url.includes("/links"))).toHaveLength(0);
    const block = (title: string) => within(dialog).getByText(title).parentElement!;
    // what the link says now, and beside it what would be written
    expect(block("What is there now (read just now)")).toHaveTextContent("What happens to the data:AggregatedNote:As it says today.");
    expect(block("What would replace it")).toHaveTextContent("What happens to the data:Copied as isNote:Summed per customer.");
    expect(within(dialog).getByText(/Correct a link:/)).toBeInTheDocument();
    expect(within(dialog).queryByText(/Remove/)).not.toBeInTheDocument();
    // the note is shown, not edited
    expect(within(dialog).queryByRole("textbox", { name: "What would replace it" })).not.toBeInTheDocument();
    expect(within(dialog).queryByDisplayValue("Summed per customer.")).not.toBeInTheDocument();
    await user.click(within(dialog).getByDisplayValue("Copied as is"));
    await user.click(await screen.findByRole("option", { name: "Transformed" }));
    expect(block("What would replace it")).toHaveTextContent("What happens to the data:Transformed");
    await user.click(within(dialog).getByRole("button", { name: "Approve" }));
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(sentBodies(fetchMock)).toEqual([{ transformation: "TRANSFORMED", revision: 9 }]);
  });

  test("a correction that clears both says so beside what the link says now", async () => {
    const row = suggestion({ id: 9, kind: "LINK", action: "CHANGE", text: null, linkKind: "DERIVED_FROM", linkId: 3, target: ref({ id: 50 }), condition: "CHANGED_SINCE" });
    serve({ ...row, current: says("Typed by a person.", "COPY") });
    open(row, "force");
    const dialog = await dialogOf("Approve anyway");
    expect(await within(dialog).findByText("Typed by a person.")).toBeInTheDocument();
    expect(within(dialog).getByText("Copied as is")).toBeInTheDocument();
    expect(within(dialog).getByText("Not stated")).toBeInTheDocument();
    expect(within(dialog).getByText("no note")).toBeInTheDocument();
  });

  test("a correction edited back to what the link says tells that approving changes nothing and does not refuse it", async () => {
    const row = suggestion({ id: 9, kind: "LINK", action: "CHANGE", text: "Kept.", linkKind: "DERIVED_FROM", linkId: 3, target: ref({ id: 50 }), transformation: "COPY" });
    serve({ ...row, current: says("Kept.", "AGGREGATED") });
    const { user } = open(row, "edit");
    const dialog = await dialogOf("Edit and approve");
    await user.click(await within(dialog).findByDisplayValue("Copied as is"));
    expect(within(dialog).queryByText(/approving changes nothing/)).not.toBeInTheDocument();
    await user.click(await screen.findByRole("option", { name: "Aggregated" }));
    expect(within(dialog).getByText(/approving changes nothing and does not refuse the suggestion/)).toHaveTextContent(
      "To refuse it, close this window and reject it.",
    );
    await user.click(within(dialog).getByDisplayValue("Aggregated"));
    await user.click(await screen.findByRole("option", { name: "Transformed" }));
    expect(within(dialog).queryByText(/approving changes nothing/)).not.toBeInTheDocument();
  });

  test("a removal shows the note and the transformation it would delete, from the suggestion read afresh", async () => {
    const stale = suggestion({
      id: 9,
      kind: "LINK",
      action: "REMOVE",
      text: null,
      linkKind: "DERIVED_FROM",
      linkId: 3,
      target: ref({ id: 50 }),
      condition: "CHANGED_SINCE",
      current: says("As the list had it.", "AGGREGATED"),
    });
    const fetchMock = serve(stale, { waiting: [{ ...stale, current: says("Joined by hand.\nThen\u200B summed.", "COPY") }] });
    open(stale, "force");
    const dialog = await dialogOf("Approve anyway");
    const now = (await within(dialog).findByText("What is there now (read just now)")).parentElement!;
    expect(now).toHaveTextContent("What happens to the data:Copied as isNote:Joined by hand.");
    expect(now).toHaveTextContent("summed.");
    expect(within(now).getByRole("img", { name: /U\+200B/ })).toBeInTheDocument();
    expect(within(dialog).queryByText(/As the list had it/)).not.toBeInTheDocument();
    // the source's list of links ends at 1,000: a removal is never looked for there
    expect(fetchMock.mock.calls.filter(([url]) => url.includes("/links"))).toHaveLength(0);
  });

  test.each([
    ["REMOVE", "ALREADY_SO"],
    ["CHANGE", "LINK_GONE"],
  ] as const)("a %s of a link that is gone (%s) claims no link and no note", async (action, condition) => {
    const row = suggestion({ id: 9, kind: "LINK", action, text: null, linkKind: "DERIVED_FROM", linkId: 3, target: ref({ id: 50 }), condition });
    serve(row);
    open(row, "force");
    const dialog = await dialogOf("Approve anyway");
    const now = (await within(dialog).findByText("What is there now (read just now)")).parentElement!;
    expect(now).toHaveTextContent(/No such link$/);
    expect(within(now).queryByText("no note")).not.toBeInTheDocument();
  });

  test("a removal of a link that went meanwhile is approved without force and without a link seen", async () => {
    const row = suggestion({ id: 9, kind: "LINK", action: "REMOVE", text: null, linkKind: "REFERENCES", linkId: 3, target: ref({ id: 50 }), condition: "ALREADY_SO" });
    const fetchMock = serve(row);
    const { user, onClose } = open(row, "force");
    const dialog = await dialogOf("Approve anyway");
    await within(dialog).findByText("No such link");
    await user.click(within(dialog).getByRole("button", { name: "Approve" }));
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(sentBodies(fetchMock)).toEqual([{ revision: 9 }]);
  });

  const derived = { id: 9, kind: "LINK" as const, action: "CHANGE" as const, linkKind: "DERIVED_FROM" as const, linkId: 3, target: ref({ id: 50 }) };

  test("a forced correction says what the dialog showed as the link, both values also where there is none", async () => {
    const row = suggestion({ ...derived, text: "New words.", transformation: "COPY", condition: "CHANGED_SINCE" });
    const current = says("Typed by a person.", null);
    const fetchMock = serve({ ...row, current });
    const { user, onClose } = open({ ...row, current }, "force");
    const dialog = await dialogOf("Approve anyway");
    await within(dialog).findByText("Typed by a person.");
    await user.click(within(dialog).getByRole("button", { name: "Approve anyway" }));
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(sentBodies(fetchMock)).toEqual([{ revision: 9, force: true, conditionStamp: "stamp-1", linkSeen: { text: "Typed by a person.", transformation: null } }]);
  });

  test("a forced removal says what the dialog showed as the link it deletes", async () => {
    const row = suggestion({ ...derived, action: "REMOVE", text: null, condition: "REJECTED_BEFORE", current: says("Typed by a person.", "COPY") });
    const fetchMock = serve(row);
    const { user, onClose } = open(row, "force");
    const dialog = await dialogOf("Approve anyway");
    await within(dialog).findByText("Typed by a person.");
    await user.click(within(dialog).getByRole("button", { name: "Approve anyway" }));
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(sentBodies(fetchMock)).toEqual([{ revision: 9, force: true, conditionStamp: "stamp-1", linkSeen: { text: "Typed by a person.", transformation: "COPY" } }]);
  });

  test.each([
    ["an addition of a link", { ...derived, linkId: null, action: "ADD" as const, text: null }],
    ["a removal of a classification", { id: 9, kind: "CLASSIFICATION" as const, action: "REMOVE" as const, text: null }],
  ])("a forced %s says nothing of a link seen", async (_, overrides) => {
    const row = suggestion({ ...overrides, condition: "CHANGED_SINCE" });
    const fetchMock = serve(row, { links: [link({ id: 3, kind: "DERIVED_FROM", target: derived.target, note: "A note." })] });
    const { user, onClose } = open(row, "force");
    const dialog = await dialogOf("Approve anyway");
    await user.click(await within(dialog).findByRole("button", { name: "Approve anyway" }));
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(sentBodies(fetchMock)).toEqual([{ revision: 9, force: true, conditionStamp: "stamp-1" }]);
  });

  test.each([
    ["CHANGE", "New words.", "COPY"],
    ["REMOVE", null, null],
  ] as const)("of a %s, a link written on since is read anew and shown, and nothing is sent again until the person says so", async (action, text, transformation) => {
    const row = suggestion({ ...derived, action, text, transformation, condition: "CHANGED_SINCE" });
    const waiting = [{ ...row, current: says("As first shown.", "COPY") }];
    let refuse = true;
    const fetchMock = serve(row, {
      waiting,
      approve: () => (refuse ? problem(409, "urn:hypatia:suggestion-revision-changed") : approvedOk()),
    });
    const { user, onClose } = open(row, "force");
    const dialog = await dialogOf("Approve anyway");
    await within(dialog).findByText("As first shown.");
    waiting[0] = { ...row, current: says("Written meanwhile.", "AGGREGATED") };
    await user.click(within(dialog).getByRole("button", { name: "Approve anyway" }));
    expect(await within(dialog).findByText(/The link, or the asset it starts at, changed after you opened this/)).toBeInTheDocument();
    refuse = false;
    expect(within(dialog).getByRole("button", { name: "Approve anyway" })).toBeDisabled();
    await user.click(within(dialog).getByRole("button", { name: "Look again" }));
    expect(await within(dialog).findByText("Written meanwhile.")).toBeInTheDocument();
    expect(sentBodies(fetchMock)).toHaveLength(1);
    await user.click(within(dialog).getByRole("button", { name: "Approve anyway" }));
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(sentBodies(fetchMock).at(-1)).toEqual({ revision: 9, force: true, conditionStamp: "stamp-1", linkSeen: { text: "Written meanwhile.", transformation: "AGGREGATED" } });
  });

  test("a correction of a link beyond what the list of links returns is shown and forced from the suggestion read afresh", async () => {
    // the list the dialog was opened from is older than the read: what is shown and sent is the read's
    const stale = suggestion({ ...derived, text: "New words.", transformation: "COPY", condition: "RIVAL", current: says("As the list had it.", null) });
    const fetchMock = serve(stale, { waiting: [{ ...stale, current: says("As it says now.", "AGGREGATED") }], links: [] });
    const { user, onClose } = open(stale, "force");
    const dialog = await dialogOf("Approve anyway");
    expect(await within(dialog).findByText("As it says now.")).toBeInTheDocument();
    expect(within(dialog).queryByText("As the list had it.")).not.toBeInTheDocument();
    expect(within(dialog).queryByText("No such link")).not.toBeInTheDocument();
    expect(within(dialog).queryByText("This cannot be approved, only rejected.")).not.toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: "Approve anyway" }));
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(sentBodies(fetchMock)).toEqual([{ revision: 9, force: true, conditionStamp: "stamp-1", linkSeen: { text: "As it says now.", transformation: "AGGREGATED" } }]);
  });

  test("of a correction under a removed end with nothing to read, neither an empty link nor a missing one is claimed", async () => {
    const row = suggestion({ ...derived, text: "New words.", condition: "ASSET_REMOVED" });
    serve(row);
    open(row, "force");
    const dialog = await dialogOf("Approve anyway");
    expect(await within(dialog).findByText("Nothing entered")).toBeInTheDocument();
    expect(within(dialog).queryByText("No such link")).not.toBeInTheDocument();
    expect(within(dialog).getByRole("button", { name: "Approve" })).toBeDisabled();
  });

  test("a correction that is already so and edited is refused in words that fit a correction", async () => {
    const row = suggestion({ id: 9, kind: "LINK", action: "CHANGE", linkKind: "DERIVED_FROM", linkId: 3, target: ref({ id: 50 }), transformation: "COPY", condition: "ALREADY_SO" });
    serve(row, { links: [link({ id: 3, kind: "DERIVED_FROM" })], approve: () => problem(409, "urn:hypatia:suggestion-already-so") });
    const { user } = open(row, "edit");
    const dialog = await dialogOf("Edit and approve");
    await user.click(await within(dialog).findByDisplayValue("Copied as is"));
    await user.click(await screen.findByRole("option", { name: "Transformed" }));
    await user.click(within(dialog).getByRole("button", { name: "Approve anyway" }));
    expect(await within(dialog).findByText("The link already says this. To change it, edit the link itself.")).toBeInTheDocument();
  });

  test("a link that is not there yet says so", async () => {
    const row = suggestion({ id: 8, kind: "LINK", action: "ADD", text: null, linkKind: "REFERENCES", target: ref({ id: 50, name: "id" }) });
    serve(row, { links: [] });
    open(row, "force");
    const dialog = await dialogOf("Approve anyway");
    expect(await within(dialog).findByText("No such link")).toBeInTheDocument();
  });
});

describe("an owner", () => {
  const owner = (overrides: Partial<Suggestion> = {}) =>
    suggestion({ id: 30, kind: "OWNER", action: "SET", text: null, owner: ownerRef(), current: { text: null, origin: null, owner: null, transformation: null, toadieOwner: null }, ...overrides });

  test("a suggested owner is approved as it is, with only the revision", async () => {
    const row = owner();
    const fetchMock = serve(row);
    const { user, onClose } = open(row, "edit");
    const dialog = await dialogOf("Edit and approve");
    await user.click(await within(dialog).findByRole("button", { name: "Approve" }));
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(sentBodies(fetchMock)).toEqual([{ revision: 9 }]);
  });

  test("another owner picked from the list is sent as ownerId", async () => {
    const row = owner();
    const fetchMock = serve(row);
    const { user, onClose } = open(row, "edit");
    const dialog = await dialogOf("Edit and approve");
    const select = await within(dialog).findByDisplayValue("Payments squad");
    await user.click(select);
    await user.click(await screen.findByRole("option", { name: "Data platform" }));
    await user.click(within(dialog).getByRole("button", { name: "Approve" }));
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(sentBodies(fetchMock)).toEqual([{ ownerId: 4, revision: 9 }]);
  });

  test("a deleted owner can only be rejected: the notice says so and the button is off", async () => {
    const row = owner({ condition: "OWNER_GONE" });
    const fetchMock = serve(row);
    open(row, "force");
    const dialog = await dialogOf("Approve anyway");
    expect(await within(dialog).findByText("This cannot be approved, only rejected.")).toBeInTheDocument();
    expect(within(dialog).getByRole("button", { name: "Approve" })).toBeDisabled();
    expect(sentBodies(fetchMock)).toEqual([]);
  });

  describe("that Toadie names another one for", () => {
    const squad = ownerRef();
    const platform = ownerRef({ id: 4, key: "data", name: "Data platform" });
    const WORDS = /^Toadie names .+ for this asset, so once this is approved/;
    const named = (toadieOwner: typeof squad | null, held: typeof squad | null = null) => ({
      text: null,
      origin: null,
      owner: held,
      transformation: null,
      toadieOwner,
    });
    const pick = async (user: ReturnType<typeof userEvent.setup>, dialog: HTMLElement, from: string, to: string) => {
      await user.click(await within(dialog).findByDisplayValue(from));
      await user.click(await screen.findByRole("option", { name: to }));
    };

    test("warns about the suggested one, and no longer once Toadie's is picked", async () => {
      const row = owner({ current: named(platform) });
      serve(row);
      const { user } = open(row, "edit");
      const dialog = await dialogOf("Edit and approve");
      expect(await within(dialog).findByText(WORDS)).toHaveTextContent("Toadie names Data platform");

      await pick(user, dialog, "Payments squad", "Data platform");
      expect(within(dialog).queryByText(WORDS)).not.toBeInTheDocument();
    });

    test("says nothing about Toadie's own, and warns once another is picked", async () => {
      const row = owner({ current: named(squad) });
      serve(row);
      const { user } = open(row, "edit");
      const dialog = await dialogOf("Edit and approve");
      await within(dialog).findByDisplayValue("Payments squad");
      expect(within(dialog).queryByText(WORDS)).not.toBeInTheDocument();

      await pick(user, dialog, "Payments squad", "Data platform");
      expect(within(dialog).getByText(WORDS)).toHaveTextContent("Toadie names Payments squad");
    });

    test("says nothing where the owner picked is the one the asset has", async () => {
      const row = owner({ current: named(ownerRef({ id: 8, name: "Core" }), platform) });
      serve(row);
      const { user } = open(row, "edit");
      const dialog = await dialogOf("Edit and approve");
      expect(await within(dialog).findByText(WORDS)).toBeInTheDocument();

      await pick(user, dialog, "Payments squad", "Data platform");
      expect(within(dialog).queryByText(WORDS)).not.toBeInTheDocument();
    });

    test("compares with what is read afresh, also when approving anyway", async () => {
      const row = owner({ condition: "CHANGED_SINCE" });
      serve(row, { waiting: [{ ...row, current: named(platform) }] });
      open(row, "force");
      const dialog = await dialogOf("Approve anyway");
      expect(await within(dialog).findByText(WORDS)).toHaveTextContent("Toadie names Data platform");
      expect(within(dialog).getByRole("button", { name: "Approve anyway" })).toBeEnabled();
    });
  });

  test("the owner of the asset is shown as it is now, as plain text", async () => {
    const row = owner();
    serve(row, {
      readAsset: () =>
        jsonResponse(200, {
          asset: asset({ id: row.asset.id, kind: "TABLE", name: "orders", revision: 9, owner: ownerRef({ name: "<b>Old team</b>" }) }),
          keys: [],
          linkCounts: { incoming: 0, outgoing: 0 },
        }),
    });
    open(row, "edit");
    const dialog = await dialogOf("Edit and approve");
    expect(await within(dialog).findByText("<b>Old team</b>")).toBeInTheDocument();
  });
});

describe("hidden characters", () => {
  const ZERO_WIDTH = "\u200b";
  const text = `Name${ZERO_WIDTH} shown${ZERO_WIDTH} in${"\u202e"} the shop.`;

  test("they are counted, kept when the person edits around them, and gone from what is sent once removed", async () => {
    const row = suggestion({ id: 9, text });
    const fetchMock = serve(row);
    const { user, onClose } = open(row, "edit");
    const dialog = await dialogOf("Edit and approve");
    const field = await within(dialog).findByRole("textbox", { name: /What would replace it/ });
    expect(within(dialog).getByText("The text holds 3 characters you cannot see")).toBeInTheDocument();
    // one kind twice, one once: the repeated one carries its count
    expect(within(dialog).getByText("\u00d72")).toBeInTheDocument();

    await user.type(field, "!");
    await user.click(within(dialog).getByRole("button", { name: "Remove them" }));
    expect(field).toHaveValue("Name shown in the shop.!");
    expect(within(dialog).queryByText(/characters you cannot see/)).not.toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: "Approve" }));
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(sentBodies(fetchMock)).toEqual([{ text: "Name shown in the shop.!", revision: 9 }]);
  });

  test("an edit that leaves them in sends the text as it was typed", async () => {
    const row = suggestion({ id: 10, text });
    const fetchMock = serve(row);
    const { user, onClose } = open(row, "edit");
    const dialog = await dialogOf("Edit and approve");
    await user.type(await within(dialog).findByRole("textbox", { name: /What would replace it/ }), "!");
    await user.click(within(dialog).getByRole("button", { name: "Approve" }));
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(sentBodies(fetchMock)).toEqual([{ text: `${text}!`, revision: 9 }]);
  });

  test("a suggestion that is not edited shows no warning about them", async () => {
    const row = suggestion({ id: 11, text });
    serve(row);
    open(row, "force");
    const dialog = await dialogOf("Approve anyway");
    await within(dialog).findByText("What a person typed.");
    expect(within(dialog).queryByText(/characters you cannot see/)).not.toBeInTheDocument();
  });
});

describe("a refusal of the approval", () => {
  const CONFLICTS: ReadonlyArray<[string, string | RegExp]> = [
    ["urn:hypatia:suggestion-revision-changed", /The asset changed after you opened this/],
    ["urn:hypatia:suggestion-condition-changed", /What stands in the way of this suggestion changed after you opened this/],
    ["urn:hypatia:suggestion-classification-gone", "The classification was deleted, so this cannot be approved."],
    ["urn:hypatia:suggestion-owner-gone", /The owner was deleted, so this cannot be approved/],
    ["urn:hypatia:suggestion-limit", "The asset would have more than 50 classifications."],
    ["urn:hypatia:suggestion-already-so", "The link is there already. To change it, edit the link itself."],
    ["urn:hypatia:suggestion-changed-since", /Somebody changed this after the agent made its suggestion/],
    ["urn:hypatia:suggestion-rejected-before", /A person rejected this same suggestion before/],
    ["urn:hypatia:suggestion-rival", /Another key suggests something different for the same thing/],
    ["urn:hypatia:suggestion-asset-removed", /The table or column, or an end of the link, is no longer in its database/],
    ["urn:hypatia:something-new", "It changed in the meantime. Nothing was changed; look again."],
  ];

  test("a busy database is named and the same approval can be sent again", async () => {
    const row = suggestion({ id: 12 });
    const busy = () => jsonResponse(409, { type: "urn:hypatia:database-busy", status: 409, databases: ["billing"] });
    const fetchMock = serve(row, { approve: busy });
    const { user, onClose } = open(row, "edit");
    const dialog = await dialogOf("Edit and approve");
    await within(dialog).findByText("What a person typed.");
    await user.click(within(dialog).getByRole("button", { name: "Approve" }));

    expect(
      await within(dialog).findByText("The database “billing” is being imported or changed, so this request changed nothing. Try again shortly."),
    ).toBeInTheDocument();
    expect(within(dialog).queryByRole("button", { name: "Look again" })).not.toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: "Approve" }));
    await waitFor(() => expect(sentBodies(fetchMock)).toHaveLength(2));
    expect(onClose).not.toHaveBeenCalled();
  });

  test.each(CONFLICTS)("a 409 of %s says what it is, offers Look again, and cannot be repeated until then", async (type, words) => {
    const row = suggestion({ id: 12 });
    const fetchMock = serve(row, { approve: () => problem(409, type) });
    const { user, onClose } = open(row, "edit");
    const dialog = await dialogOf("Edit and approve");
    await within(dialog).findByText("What a person typed.");
    await user.click(within(dialog).getByRole("button", { name: "Approve" }));

    const failure = await within(dialog).findByText("Not approved");
    expect(failure).toBeInTheDocument();
    expect(within(dialog).getByText(words)).toBeInTheDocument();
    expect(within(dialog).getByRole("button", { name: "Look again" })).toBeInTheDocument();
    expect(within(dialog).getByRole("button", { name: "Approve" })).toBeDisabled();
    expect(onClose).not.toHaveBeenCalled();
    expect(sentBodies(fetchMock)).toHaveLength(1);
  });

  test("a 409 without a type is the general one", async () => {
    const row = suggestion({ id: 13 });
    serve(row, { approve: () => jsonResponse(409, { title: "Conflict", status: 409 }) });
    const { user } = open(row, "edit");
    const dialog = await dialogOf("Edit and approve");
    await within(dialog).findByText("What a person typed.");
    await user.click(within(dialog).getByRole("button", { name: "Approve" }));
    expect(await within(dialog).findByText("It changed in the meantime. Nothing was changed; look again.")).toBeInTheDocument();
  });

  test("Look again reads the asset and what waits anew, and the approval can be repeated with what was read", async () => {
    const row = suggestion({ id: 14 });
    let revision = 9;
    let refused = true;
    const fetchMock = serve(row, {
      approve: () => (refused ? problem(409, "urn:hypatia:suggestion-revision-changed") : approvedOk()),
      readAsset: () =>
        jsonResponse(200, {
          asset: asset({ id: 30, kind: "COLUMN", name: "email", revision, description: `Revision ${revision}.` }),
          keys: [],
          linkCounts: { incoming: 0, outgoing: 0 },
        }),
    });
    const { user, onClose } = open(row, "edit");
    const dialog = await dialogOf("Edit and approve");
    await within(dialog).findByText("Revision 9.");
    revision = 10;
    await user.click(within(dialog).getByRole("button", { name: "Approve" }));
    await user.click(await within(dialog).findByRole("button", { name: "Look again" }));
    expect(await within(dialog).findByText("Revision 10.")).toBeInTheDocument();
    refused = false;
    await user.click(within(dialog).getByRole("button", { name: "Approve" }));
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(sentBodies(fetchMock)).toEqual([{ revision: 9 }, { revision: 10 }]);
  });

  test.each<[string, number]>([
    ["a 500", 500],
    ["a 403", 403],
  ])("%s says only that saving failed, with the status", async (_name, status) => {
    const row = suggestion({ id: 15 });
    serve(row, { approve: () => problem(status) });
    const { user } = open(row, "edit");
    const dialog = await dialogOf("Edit and approve");
    await within(dialog).findByText("What a person typed.");
    await user.click(within(dialog).getByRole("button", { name: "Approve" }));
    expect(await within(dialog).findByText(`Save failed (${status})`)).toBeInTheDocument();
    expect(within(dialog).queryByRole("button", { name: "Look again" })).not.toBeInTheDocument();
    // A failure that is not a conflict can be tried again.
    expect(within(dialog).getByRole("button", { name: "Approve" })).toBeEnabled();
  });

  test("a 400 shows the server's own words", async () => {
    const row = suggestion({ id: 16 });
    serve(row, { approve: () => problem(400, undefined, "text must not contain the invisible character U+200B") });
    const { user } = open(row, "edit");
    const dialog = await dialogOf("Edit and approve");
    await within(dialog).findByText("What a person typed.");
    await user.click(within(dialog).getByRole("button", { name: "Approve" }));
    expect(await within(dialog).findByText("text must not contain the invisible character U+200B")).toBeInTheDocument();
  });

  test("a network failure says so", async () => {
    const row = suggestion({ id: 17 });
    serve(row, {
      approve: () => {
        throw new TypeError("Failed to fetch");
      },
    });
    const { user } = open(row, "edit");
    const dialog = await dialogOf("Edit and approve");
    await within(dialog).findByText("What a person typed.");
    await user.click(within(dialog).getByRole("button", { name: "Approve" }));
    expect(await within(dialog).findByText("Save failed. Check your connection and try again.")).toBeInTheDocument();
  });

  test.each<[string, Response]>([
    ["a 404", problem(404)],
    ["a 409 that it is no longer pending", problem(409, "urn:hypatia:suggestion-not-pending")],
  ])("%s means it waits no more: there is nothing left to do but close, and the lists are refreshed", async (_name, answer) => {
    const row = suggestion({ id: 18 });
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const invalidated = vi.spyOn(queryClient, "invalidateQueries");
    serve(row, { approve: () => answer.clone() });
    const { user, onClose } = open(row, "edit", queryClient);
    const dialog = await dialogOf("Edit and approve");
    await within(dialog).findByText("What a person typed.");
    await user.click(within(dialog).getByRole("button", { name: "Approve" }));

    expect(await within(dialog).findByText(/This suggestion no longer waits/)).toBeInTheDocument();
    expect(within(dialog).queryByRole("button", { name: "Approve" })).not.toBeInTheDocument();
    expect(within(dialog).queryByRole("button", { name: "Look again" })).not.toBeInTheDocument();
    expect(within(dialog).queryByText("Cancel")).not.toBeInTheDocument();
    await waitFor(() => expect(invalidated).toHaveBeenCalled());
    // Both the lists and the count of suggestions hang on this key.
    expect(invalidated.mock.calls.some(([filters]) => JSON.stringify(filters?.queryKey).includes("suggestions"))).toBe(true);
    expect(onClose).not.toHaveBeenCalled();
    await user.click(within(dialog).getAllByRole("button", { name: "Close" }).at(-1)!);
    expect(onClose).toHaveBeenCalledTimes(1);
  });
});

describe("the fresh read", () => {
  test("a suggestion that no longer waits is said so at once, with nothing to approve", async () => {
    const row = suggestion({ id: 19 });
    const fetchMock = serve(row, { waiting: [] });
    const { user, onClose } = open(row, "force");
    const dialog = await dialogOf("Approve anyway");
    expect(await within(dialog).findByText(/This suggestion no longer waits/)).toBeInTheDocument();
    expect(within(dialog).queryByRole("button", { name: "Approve anyway" })).not.toBeInTheDocument();
    expect(sentBodies(fetchMock)).toEqual([]);
    await user.click(within(dialog).getAllByRole("button", { name: "Close" }).at(-1)!);
    expect(onClose).toHaveBeenCalledTimes(1);
  });

  test("a read that fails says so and Look again tries it once more", async () => {
    const row = suggestion({ id: 20 });
    let failing = true;
    serve(row, {
      readAsset: () =>
        failing
          ? problem(500)
          : jsonResponse(200, {
              asset: asset({ id: 30, kind: "COLUMN", name: "email", revision: 9, description: "Read at last." }),
              keys: [],
              linkCounts: { incoming: 0, outgoing: 0 },
            }),
    });
    const { user } = open(row, "force");
    const dialog = await dialogOf("Approve anyway");
    expect(await within(dialog).findByText("Could not read what is there now")).toBeInTheDocument();
    // Nothing can be approved over a read that failed: there is no revision to send.
    expect(within(dialog).getByRole("button", { name: "Approve" })).toBeDisabled();
    failing = false;
    await user.click(within(dialog).getByRole("button", { name: "Look again" }));
    expect(await within(dialog).findByText("Read at last.")).toBeInTheDocument();
    expect(within(dialog).queryByText("Could not read what is there now")).not.toBeInTheDocument();
    expect(within(dialog).getByRole("button", { name: "Approve" })).toBeEnabled();
  });

  test("the whole of what waits on the asset is looked through for the suggestion, page by page", async () => {
    const row = suggestion({ id: 250 });
    const others = Array.from({ length: 100 }, (_, index) => suggestion({ id: 1000 + index }));
    const asked: string[] = [];
    vi.stubGlobal(
      "fetch",
      mockFetch([
        {
          match: "/api/v1/suggestions",
          respond: (url) => {
            asked.push(url);
            const pageNumber = Number(new URL(url, "http://x").searchParams.get("page"));
            return jsonResponse(200, { items: pageNumber === 1 ? others : [row], page: pageNumber, pageSize: 100, total: 101 });
          },
        },
        {
          match: /\/api\/v1\/assets\/\d+$/,
          respond: () =>
            jsonResponse(200, {
              asset: asset({ id: 30, kind: "COLUMN", name: "email", revision: 9, description: "What a person typed." }),
              keys: [],
              linkCounts: { incoming: 0, outgoing: 0 },
            }),
        },
      ]),
    );
    open(row, "force");
    const dialog = await dialogOf("Approve anyway");
    expect(await within(dialog).findByText("What a person typed.")).toBeInTheDocument();
    expect(within(dialog).queryByText(/no longer waits/)).not.toBeInTheDocument();
    expect(asked).toHaveLength(2);
  });
});

describe("what cannot be approved", () => {
  test("a deleted classification can only be rejected: the notice says so and the button is off", async () => {
    const row = suggestion({ id: 21, kind: "CLASSIFICATION", action: "ADD", text: null, condition: "CLASSIFICATION_GONE" });
    const fetchMock = serve(row);
    open(row, "force");
    const dialog = await dialogOf("Approve anyway");
    expect(await within(dialog).findByText("This cannot be approved, only rejected.")).toBeInTheDocument();
    expect(within(dialog).getByRole("button", { name: "Approve" })).toBeDisabled();
    expect(sentBodies(fetchMock)).toEqual([]);
  });

  test("a link to a removed end cannot be forced, only rejected", async () => {
    const link = suggestion({ id: 22, kind: "LINK", action: "ADD", text: null, linkKind: "REFERENCES", target: ref({ id: 50 }), condition: "ASSET_REMOVED" });
    serve(link);
    const first = open(link, "force");
    const dialog = await dialogOf("Approve anyway");
    expect(await within(dialog).findByText("This cannot be approved, only rejected.")).toBeInTheDocument();
    expect(within(dialog).getByRole("button", { name: "Approve" })).toBeDisabled();
    await first.user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    expect(first.onClose).toHaveBeenCalledTimes(1);
  });

  test("a correction of a link that was removed can only be rejected", async () => {
    const gone = suggestion({ id: 23, kind: "LINK", action: "CHANGE", linkKind: "REFERENCES", linkId: 3, target: ref({ id: 50 }), condition: "LINK_GONE" });
    serve(gone);
    open(gone, "force");
    const dialog = await dialogOf("Approve anyway");
    expect(await within(dialog).findByText("This cannot be approved, only rejected.")).toBeInTheDocument();
    expect(within(dialog).getAllByText(/The link this correction is about has been removed/).length).toBeGreaterThan(0);
    expect(within(dialog).getByRole("button", { name: "Approve" })).toBeDisabled();
    expect(within(dialog).getByText("No such link")).toBeInTheDocument();
  });

  test("a suggestion whose condition the server did not judge cannot be approved", async () => {
    const row = suggestion({ id: 23 });
    serve(row, { waiting: [{ ...row, condition: null }] });
    open(row, "force");
    const dialog = await dialogOf("Approve anyway");
    await within(dialog).findByText("What a person typed.");
    expect(within(dialog).getByRole("button", { name: "Approve" })).toBeDisabled();
  });

  test("a blank text is refused before anything is sent", async () => {
    const row = suggestion({ id: 24 });
    const fetchMock = serve(row);
    const { user } = open(row, "edit");
    const dialog = await dialogOf("Edit and approve");
    const field = await within(dialog).findByRole("textbox", { name: /What would replace it/ });
    await user.clear(field);
    await user.type(field, "   ");
    expect(within(dialog).getByText(/A text cannot be blank/)).toBeInTheDocument();
    expect(within(dialog).getByRole("button", { name: "Approve" })).toBeDisabled();
    expect(sentBodies(fetchMock)).toEqual([]);
  });
});

describe("a suggested reference to Toadie", () => {
  const nowBlock = (dialog: HTMLElement) => within(dialog).getByText("What is there now (read just now)").parentElement!;
  const replacement = (dialog: HTMLElement) => within(dialog).getByText("What would replace it").parentElement!;

  test("approved anyway it is not edited; an addition is shown beside the asset's own references, with what it would do to the owner", async () => {
    const owner = ownerRef({ name: "Payments" });
    const reference = suggestedReference({ title: "Checkout service", ownerEffect: { toadieOwnerNow: null, toadieOwnerThen: owner } });
    const row = referenceSuggestion({ id: 30, reference, text: "Found in its README", condition: "RIVAL" });
    const fetchMock = serve(row, {
      references: [
        toadieReference({ id: 1, kind: "USED_BY", identifier: "nightly" }),
        toadieReference({ id: 2, identifier: "of-the-schema", inherited: true }),
      ],
    });
    const { user, onClose } = open(row, "force");
    const dialog = await dialogOf("Approve anyway");
    expect(await within(dialog).findByText("dataset / nightly")).toBeInTheDocument();
    expect(nowBlock(dialog)).toHaveTextContent("Used bydataset / nightly");
    // what is said above the asset is not its own, and another entity beside it would not replace it
    expect(within(dialog).queryByText("dataset / of-the-schema")).not.toBeInTheDocument();
    expect(replacement(dialog)).toHaveTextContent("Add a Toadie reference");
    expect(replacement(dialog)).toHaveTextContent("Same asCheckout serviceservice / checkout");
    expect(replacement(dialog)).toHaveTextContent("Note:Found in its README");
    expect(within(dialog).getAllByText(/^If approved, Toadie gives this asset the owner Payments\./)).toHaveLength(1);
    expect(within(dialog).queryByRole("textbox")).not.toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: "Approve anyway" }));
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(sentBodies(fetchMock)).toEqual([{ revision: 9, force: true, conditionStamp: "stamp-1" }]);
  });

  test("an addition to an asset that has none of its own says so", async () => {
    const row = referenceSuggestion({ id: 31, condition: "RIVAL" });
    serve(row, { references: [toadieReference({ id: 2, inherited: true })] });
    open(row, "force");
    const dialog = await dialogOf("Approve anyway");
    expect(await within(dialog).findByText("No Toadie reference of its own")).toBeInTheDocument();
    expect(within(dialog).queryByText(/owner/i)).not.toBeInTheDocument();
  });

  test("a removal is shown beside the reference it would delete, its note once", async () => {
    const owner = ownerRef({ name: "Payments" });
    const reference = suggestedReference({ referenceId: 9, ownerEffect: { toadieOwnerNow: owner, toadieOwnerThen: null } });
    const row = referenceSuggestion({
      id: 32,
      action: "REMOVE",
      reference,
      condition: "RIVAL",
      current: says("Entered by a person", null),
    });
    serve(row, { references: [toadieReference({ id: 9, identifier: "checkout", blueprint: "service", note: "Entered by a person" })] });
    open(row, "force");
    const dialog = await dialogOf("Approve anyway");
    expect(await within(dialog).findByText("Entered by a person")).toBeInTheDocument();
    expect(nowBlock(dialog)).toHaveTextContent("Same asservice / checkoutNote on the reference:Entered by a person");
    expect(replacement(dialog)).toHaveTextContent("Remove a Toadie reference");
    expect(replacement(dialog)).not.toHaveTextContent("Entered by a person");
    expect(within(dialog).getByText(/^If approved, this asset no longer gets the owner Payments from this reference\./)).toBeInTheDocument();
  });

  test("a removal of a reference that is gone says so", async () => {
    const row = referenceSuggestion({
      id: 33,
      action: "REMOVE",
      reference: suggestedReference({ referenceId: 9 }),
      condition: "ALREADY_SO",
    });
    serve(row, { references: [toadieReference({ id: 10 })] });
    open(row, "force");
    const dialog = await dialogOf("Approve anyway");
    expect(await within(dialog).findByText("No such reference")).toBeInTheDocument();
  });

  test("shows the title and note of the fresh read, not those the list had", async () => {
    const listed = referenceSuggestion({
      id: 36,
      reference: suggestedReference({ title: "Old title" }),
      text: "Old note",
      condition: "RIVAL",
    });
    const fresh = { ...listed, reference: suggestedReference({ title: "Checkout service" }), text: "Corrected since" };
    serve(listed, { waiting: [fresh] });
    open(listed, "force");
    const dialog = await dialogOf("Approve anyway");
    expect(await within(dialog).findByText("Checkout service")).toBeInTheDocument();
    expect(replacement(dialog)).toHaveTextContent("Note:Corrected since");
    expect(within(dialog).queryByText("Old title")).not.toBeInTheDocument();
    expect(within(dialog).queryByText("Old note")).not.toBeInTheDocument();
  });

  test("an own reference that is not current is said to be so beside an addition", async () => {
    const row = referenceSuggestion({ id: 37, condition: "RIVAL" });
    serve(row, {
      references: [
        toadieReference({ id: 1, identifier: "lost", toadieState: "GONE", goneSince: null }),
        toadieReference({ id: 2, identifier: "typo", toadieState: "UNKNOWN" }),
        toadieReference({ id: 3, identifier: "blind", toadieState: "NOT_READ" }),
      ],
    });
    open(row, "force");
    const dialog = await dialogOf("Approve anyway");
    expect(await within(dialog).findByText("No longer in Toadie")).toBeInTheDocument();
    expect(within(nowBlock(dialog)).getByText("Not found in Toadie")).toBeInTheDocument();
    expect(within(nowBlock(dialog)).getByText("Not checked in Toadie")).toBeInTheDocument();
  });

  test("one whose asset is gone can only be rejected, in words of its own", async () => {
    const row = referenceSuggestion({ id: 38, condition: "ASSET_REMOVED" });
    serve(row);
    open(row, "force");
    const dialog = await dialogOf("Approve anyway");
    const words = "What this suggestion is about is no longer in its database, so it cannot be approved. Reject it.";
    expect((await within(dialog).findAllByText(words)).length).toBeGreaterThanOrEqual(1);
    expect(within(dialog).queryByText(/The table or column, or an end of the link/)).not.toBeInTheDocument();
    expect(within(dialog).getByRole("button", { name: "Approve" })).toBeDisabled();
  });

  test("an asset that went after the dialog was read is refused in the same words", async () => {
    const row = referenceSuggestion({ id: 39, condition: "RIVAL" });
    serve(row, { approve: () => problem(409, "urn:hypatia:suggestion-asset-removed") });
    const { user } = open(row, "force");
    const dialog = await dialogOf("Approve anyway");
    await user.click(await within(dialog).findByRole("button", { name: "Approve anyway" }));
    expect(
      await within(dialog).findByText("What this suggestion is about is no longer in its database, so it cannot be approved. Reject it."),
    ).toBeInTheDocument();
  });

  test("what changed since is explained as it can change for a reference", async () => {
    const row = referenceSuggestion({ id: 34, condition: "CHANGED_SINCE" });
    serve(row, { approve: () => problem(409, "urn:hypatia:suggestion-changed-since") });
    const { user } = open(row, "force");
    const dialog = await dialogOf("Approve anyway");
    const words = /the entity of Toadie that was meant may be gone, another one may have its name, or somebody removed this reference/;
    await user.click(await within(dialog).findByRole("button", { name: "Approve anyway" }));
    expect(await within(dialog).findByText("Not approved")).toBeInTheDocument();
    // the badge's description, the notice and the refusal: each the words of a reference
    expect(within(dialog).getAllByText(words).length).toBeGreaterThanOrEqual(2);
    expect(within(dialog).queryByText(/Somebody changed this after the agent made its suggestion/)).not.toBeInTheDocument();
  });

  test("a full asset is refused in the words of references", async () => {
    const row = referenceSuggestion({ id: 35, condition: "RIVAL" });
    serve(row, { approve: () => problem(409, "urn:hypatia:suggestion-limit") });
    const { user } = open(row, "force");
    const dialog = await dialogOf("Approve anyway");
    await user.click(await within(dialog).findByRole("button", { name: "Approve anyway" }));
    expect(
      await within(dialog).findByText("This asset already has 50 Toadie references of its own, the most one takes."),
    ).toBeInTheDocument();
  });

  const noteField = (dialog: HTMLElement) => within(dialog).findByRole("textbox", { name: /Note on the reference/ });

  test("its note is edited in a field, and is not shown a second time", async () => {
    const row = referenceSuggestion({ id: 40, text: "Found in its README" });
    const fetchMock = serve(row);
    const { user, onClose } = open(row, "edit");
    const dialog = await dialogOf("Edit and approve");
    const field = await noteField(dialog);
    expect(field).toHaveValue("Found in its README");
    expect(replacement(dialog)).toHaveTextContent("Add a Toadie reference");
    expect(replacement(dialog)).toHaveTextContent("Same asservice / checkout");
    expect(replacement(dialog)).not.toHaveTextContent("Found in its README");
    await user.clear(field);
    await user.type(field, "Named in its README");
    await user.click(within(dialog).getByRole("button", { name: "Approve" }));
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(sentBodies(fetchMock)).toEqual([{ text: "Named in its README", revision: 9 }]);
  });

  test.each([
    ["emptied", "Found in its README", "", { text: "", revision: 9 }],
    ["left as spaces", "Found in its README", "   ", { text: "", revision: 9 }],
    ["added where the agent gave none", null, "Seen by a person", { text: "Seen by a person", revision: 9 }],
    ["spaces where the agent gave none", null, "   ", { revision: 9 }],
  ])("a note %s is sent as what it is", async (_, agents, typed, body) => {
    const row = referenceSuggestion({ id: 41, text: agents });
    const fetchMock = serve(row);
    const { user, onClose } = open(row, "edit");
    const dialog = await dialogOf("Edit and approve");
    const field = await noteField(dialog);
    expect(field).toHaveAttribute("placeholder", "no note");
    await user.clear(field);
    if (typed) await user.type(field, typed);
    expect(within(dialog).queryByText(/A text cannot be blank/)).not.toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: "Approve" }));
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(sentBodies(fetchMock)).toEqual([body]);
  });

  test("characters that cannot be seen in its note are named", async () => {
    const row = referenceSuggestion({ id: 42, text: "Read\u200bme" });
    serve(row);
    const { user } = open(row, "edit");
    const dialog = await dialogOf("Edit and approve");
    expect(await within(dialog).findByText("The text holds 1 character you cannot see")).toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: "Remove them" }));
    expect(await noteField(dialog)).toHaveValue("Readme");
  });

  test("a note edited over what stands in the way is sent with force", async () => {
    const row = referenceSuggestion({ id: 43, condition: "RIVAL" });
    const fetchMock = serve(row);
    const { user, onClose } = open(row, "edit");
    const dialog = await dialogOf("Edit and approve");
    await user.type(await noteField(dialog), "Mine");
    await user.click(within(dialog).getByRole("button", { name: "Approve anyway" }));
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(sentBodies(fetchMock)).toEqual([{ text: "Mine", revision: 9, force: true, conditionStamp: "stamp-1" }]);
  });

  test("one the asset has already is approved as it is, and another note is told to be impossible before it is sent", async () => {
    const row = referenceSuggestion({ id: 44, text: "why", condition: "ALREADY_SO" });
    const fetchMock = serve(row);
    const { user, onClose } = open(row, "edit");
    const dialog = await dialogOf("Edit and approve");
    const words = /This asset has this reference already, and approving does not change its note/;
    const field = await noteField(dialog);
    expect(within(dialog).queryByText(words)).not.toBeInTheDocument();
    await user.type(field, " not");
    expect(within(dialog).getByText(words)).toBeInTheDocument();
    expect(within(dialog).getByRole("button", { name: "Approve" })).toBeDisabled();
    expect(within(dialog).queryByRole("button", { name: "Approve anyway" })).not.toBeInTheDocument();
    await user.clear(field);
    await user.type(field, "why");
    expect(within(dialog).queryByText(words)).not.toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: "Approve" }));
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(sentBodies(fetchMock)).toEqual([{ revision: 9 }]);
  });

  test("a space typed at an end of the note of one the asset has already is no other note", async () => {
    const row = referenceSuggestion({ id: 46, text: "why", condition: "ALREADY_SO" });
    const fetchMock = serve(row);
    const { user, onClose } = open(row, "edit");
    const dialog = await dialogOf("Edit and approve");
    await user.type(await noteField(dialog), " ");
    expect(within(dialog).queryByText(/approving does not change its note/)).not.toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: "Approve" }));
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(sentBodies(fetchMock)).toEqual([{ revision: 9 }]);
  });

  test("one that was added meanwhile is refused in words that speak of a reference", async () => {
    const row = referenceSuggestion({ id: 45 });
    serve(row, { approve: () => problem(409, "urn:hypatia:suggestion-already-so") });
    const { user } = open(row, "edit");
    const dialog = await dialogOf("Edit and approve");
    await user.type(await noteField(dialog), "Mine");
    await user.click(within(dialog).getByRole("button", { name: "Approve" }));
    expect(
      await within(dialog).findByText("This asset has this reference already, so approving cannot set its note. Nothing was changed."),
    ).toBeInTheDocument();
    expect(within(dialog).queryByText(/link/i)).not.toBeInTheDocument();
  });
});
