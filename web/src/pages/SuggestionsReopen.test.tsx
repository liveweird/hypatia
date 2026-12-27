import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { act, screen, waitFor, within } from "@testing-library/react";
import { QueryClient } from "@tanstack/react-query";
import Suggestions from "./Suggestions";
import type { Suggestion } from "../api/suggestions";
import { page } from "../test/assetFixtures";
import { database } from "../test/databaseFixtures";
import { jsonResponse, mockFetch } from "../test/http";
import { renderWithProviders, renderWithRouter } from "../test/render";
import { suggestion } from "../test/suggestionFixtures";
import { showSuccessToast } from "../utils/toast";

vi.mock("../utils/toast", () => ({ showSuccessToast: vi.fn() }));

// Reopening a rejected suggestion: the only thing that can be done with one that was decided.

const DECIDED_AT = Date.now() - 60_000;
const rejected = suggestion({
  id: 5,
  status: "REJECTED",
  decidedByName: "Ada",
  decidedAt: DECIDED_AT,
  reason: "Wrong table",
});
const NAME = "Reopen: Set the description, customers.email";

/** The server: the list of one status, and the reopening, which takes the row off the rejected list. */
function stack({ answer, items = [rejected] }: { answer?: () => Response; items?: Suggestion[] } = {}) {
  let rows = items;
  const fetchMock = mockFetch([
    {
      method: "POST",
      match: "/api/v1/suggestions/5/reopen",
      respond: () => {
        if (answer) return answer();
        rows = [];
        return new Response(null, { status: 204 });
      },
    },
    { match: "/api/v1/suggestions", respond: () => jsonResponse(200, page(rows)) },
    { match: "/api/v1/databases", respond: { status: 200, body: page([database()]) } },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}

const listReads = (fetchMock: ReturnType<typeof stack>) =>
  fetchMock.mock.calls.filter(([url]) => String(url).startsWith("/api/v1/suggestions?")).length;
const posts = (fetchMock: ReturnType<typeof stack>) => fetchMock.mock.calls.filter(([, init]) => init?.method === "POST");

async function ask() {
  await userEvent.click(await screen.findByRole("button", { name: NAME }));
  return screen.findByRole("dialog", { name: "Reopen this suggestion?" });
}

describe("Suggestions page: reopening", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test.each(["PENDING", "APPROVED", "OBSOLETE"] as const)("a %s suggestion has no button to reopen it", async (status) => {
    stack({ items: [suggestion({ id: 5, status })] });
    renderWithProviders(<Suggestions />, { route: `/suggestions?status=${status}` });
    await screen.findByText("The address invoices are sent to.");
    expect(screen.queryByRole("button", { name: /^Reopen/ })).not.toBeInTheDocument();
  });

  test("the button is off while the rows on screen are those of the filters before", async () => {
    let release: (() => void) | undefined;
    vi.stubGlobal(
      "fetch",
      mockFetch([
        {
          match: "/api/v1/suggestions",
          respond: (url) =>
            url.includes("kind=")
              ? new Promise<Response>((resolve) => (release = () => resolve(jsonResponse(200, page([rejected])))))
              : jsonResponse(200, page([rejected])),
        },
        { match: "/api/v1/databases", respond: { status: 200, body: page([database()]) } },
      ]),
    );
    renderWithProviders(<Suggestions />, { route: "/suggestions?status=REJECTED" });
    const button = await screen.findByRole("button", { name: NAME });
    expect(button).toBeEnabled();
    await userEvent.click(screen.getByRole("button", { name: /Filters/ }));
    await userEvent.click(screen.getByRole("combobox", { name: "Kind" }));
    await userEvent.click(await screen.findByRole("option", { name: "Description" }));
    await waitFor(() => expect(screen.getByRole("button", { name: NAME })).toBeDisabled());
    release?.();
    await waitFor(() => expect(screen.getByRole("button", { name: NAME })).toBeEnabled());
  });

  test("the dialog says what reopening does, and cancelling sends nothing", async () => {
    const fetchMock = stack();
    renderWithProviders(<Suggestions />, { route: "/suggestions?status=REJECTED" });
    expect(await screen.findByRole("button", { name: NAME })).toHaveTextContent("Reopen");
    const dialog = await ask();
    expect(dialog).toHaveTextContent(
      "It will wait for a decision again, as the agent made it. The rejection and its reason are not kept.",
    );
    await userEvent.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(posts(fetchMock)).toHaveLength(0);
  });

  test("confirming closes the dialog, says so, reads the list again and leaves the keyboard on the list", async () => {
    const fetchMock = stack();
    renderWithProviders(<Suggestions />, { route: "/suggestions?status=REJECTED" });
    const dialog = await ask();
    const reads = listReads(fetchMock);
    await userEvent.click(within(dialog).getByRole("button", { name: "Reopen" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(showSuccessToast).toHaveBeenCalledWith("Suggestion reopened");
    expect(posts(fetchMock).map(([url, init]) => [url, JSON.parse(String(init?.body))])).toEqual([
      ["/api/v1/suggestions/5/reopen", { decidedAt: DECIDED_AT }],
    ]);
    expect(listReads(fetchMock)).toBeGreaterThan(reads);
    expect(screen.queryByRole("button", { name: NAME })).not.toBeInTheDocument();
    await waitFor(() => expect(screen.getByRole("group", { name: "Suggestions" })).toHaveFocus());
  });

  test("a rejection made since the dialog was opened is kept: what was asked about is sent, and the newer reason is read", async () => {
    let row = rejected;
    const newer = { ...rejected, decidedByName: "Bea", decidedAt: DECIDED_AT + 1000, reason: "Still the wrong table" };
    const fetchMock = mockFetch([
      {
        method: "POST",
        match: "/api/v1/suggestions/5/reopen",
        respond: () => jsonResponse(409, { status: 409, type: "urn:hypatia:suggestion-decided-again" }),
      },
      { match: "/api/v1/suggestions", respond: () => jsonResponse(200, page([row])) },
      { match: "/api/v1/databases", respond: { status: 200, body: page([database()]) } },
    ]);
    vi.stubGlobal("fetch", fetchMock);
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    renderWithProviders(<Suggestions />, { route: "/suggestions?status=REJECTED", queryClient });
    const dialog = await ask();
    // The list is read again under the open dialog, and shows the newer rejection.
    row = newer;
    await act(() => queryClient.invalidateQueries({ queryKey: ["suggestions"] }));
    expect(await screen.findByText("Still the wrong table")).toBeInTheDocument();
    await userEvent.click(within(dialog).getByRole("button", { name: "Reopen" }));
    expect(await within(dialog).findByRole("alert")).toHaveTextContent("rejected it again meanwhile");
    expect(within(dialog).getByRole("button", { name: "Reopen" })).toBeDisabled();
    expect(posts(fetchMock).map(([, init]) => JSON.parse(String(init?.body)))).toEqual([{ decidedAt: DECIDED_AT }]);
  });

  test.each([
    [409, "urn:hypatia:suggestion-not-rejected", "Somebody has reopened this suggestion already.", true],
    [
      409,
      "urn:hypatia:suggestion-decided-again",
      "Somebody has reopened this suggestion and rejected it again meanwhile. Close this and look at the newer rejection first.",
      true,
    ],
    [
      409,
      "urn:hypatia:suggestion-end-gone",
      "The other end of this link is no longer in the catalog, so the suggestion cannot wait again.",
      false,
    ],
    [
      409,
      "urn:hypatia:suggestion-fact-waiting",
      "The same key has another suggestion waiting about the same thing. Decide that one first.",
      false,
    ],
    [404, "about:blank", "This suggestion no longer exists.", true],
  ])("a %i %s is said in the dialog, and the list is read again", async (status, type, words, over) => {
    const fetchMock = stack({ answer: () => jsonResponse(status, { status, type, detail: "secret words" }) });
    renderWithProviders(<Suggestions />, { route: "/suggestions?status=REJECTED" });
    const dialog = await ask();
    const reads = listReads(fetchMock);
    await userEvent.click(within(dialog).getByRole("button", { name: "Reopen" }));
    expect(await within(dialog).findByText(words)).toBeInTheDocument();
    expect(within(dialog).getByText("The suggestion could not be reopened")).toBeInTheDocument();
    expect(dialog).not.toHaveTextContent("secret");
    expect(listReads(fetchMock)).toBeGreaterThan(reads);
    const confirm = within(dialog).getByRole("button", { name: "Reopen" });
    if (over) expect(confirm).toBeDisabled();
    else expect(confirm).toBeEnabled();
  });

  test("cancelling after a refusal that took the row off the list leaves the keyboard on the list", async () => {
    let gone = false;
    vi.stubGlobal(
      "fetch",
      mockFetch([
        {
          method: "POST",
          match: "/api/v1/suggestions/5/reopen",
          respond: () => {
            gone = true;
            return jsonResponse(404, { status: 404 });
          },
        },
        { match: "/api/v1/suggestions", respond: () => jsonResponse(200, page(gone ? [] : [rejected])) },
        { match: "/api/v1/databases", respond: { status: 200, body: page([database()]) } },
      ]),
    );
    renderWithProviders(<Suggestions />, { route: "/suggestions?status=REJECTED" });
    const dialog = await ask();
    await userEvent.click(within(dialog).getByRole("button", { name: "Reopen" }));
    await within(dialog).findByText("This suggestion no longer exists.");
    await userEvent.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    await waitFor(() => expect(screen.getByRole("group", { name: "Suggestions" })).toHaveFocus());
  });

  test("another filter set on screen closes the dialog, which was about a row of the one before", async () => {
    const fetchMock = stack();
    const { router } = renderWithRouter([{ path: "/suggestions", element: <Suggestions /> }], {
      entries: ["/suggestions?status=APPROVED", "/suggestions?status=REJECTED"],
    });
    // The last entry is the one on screen.
    await ask();
    await act(() => router.navigate(-1));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(posts(fetchMock)).toHaveLength(0);
  });
});
