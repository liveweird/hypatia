import { afterEach, describe, expect, test, vi } from "vitest";
import { act, renderHook, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import type { ReactNode } from "react";
import { ApiError } from "../api/http";
import i18n from "../i18n";
import { jsonResponse, mockFetch } from "../test/http";
import { suggestion } from "../test/suggestionFixtures";
import { reopenIsOver, reopenRefusal, useSuggestionReopen } from "./useSuggestionReopen";
import { showSuccessToast } from "../utils/toast";

vi.mock("../utils/toast", () => ({ showSuccessToast: vi.fn() }));

const rejected = { ...suggestion({ id: 5, status: "REJECTED" }), decidedAt: 1_700_000_000_000 };
const REFRESHED = [["suggestions"], ["assets"], ["graph"], ["overview"]];

function setup(answer: () => Response = () => new Response(null, { status: 204 })) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const invalidate = vi.spyOn(client, "invalidateQueries");
  const fetchMock = mockFetch([{ method: "POST", match: "/api/v1/suggestions/5/reopen", respond: answer }]);
  vi.stubGlobal("fetch", fetchMock);
  const onDone = vi.fn();
  const wrapper = ({ children }: { children: ReactNode }) => <QueryClientProvider client={client}>{children}</QueryClientProvider>;
  const hook = renderHook(() => useSuggestionReopen(onDone), { wrapper });
  const refreshed = () => invalidate.mock.calls.map(([filters]) => filters?.queryKey);
  const confirm = () => {
    act(() => hook.result.current.requestDelete(rejected));
    act(() => hook.result.current.confirmDelete());
  };
  return { ...hook, fetchMock, onDone, refreshed, confirm };
}

describe("useSuggestionReopen", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  test("confirming posts the rejection that was asked about, reads again what a decision changes, closes and says it is done", async () => {
    const { result, fetchMock, onDone, refreshed, confirm } = setup();
    confirm();
    await waitFor(() => expect(onDone).toHaveBeenCalledTimes(1));
    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(JSON.parse(String(fetchMock.mock.calls[0][1]?.body))).toEqual({ decidedAt: 1_700_000_000_000 });
    expect(showSuccessToast).toHaveBeenCalledWith("Suggestion reopened");
    expect(refreshed()).toEqual(REFRESHED);
    expect(result.current.opened).toBe(false);
  });

  test.each([404, 409])("a %i says what was shown is not so any more: it is read again and the dialog stays", async (status) => {
    const { result, onDone, refreshed, confirm } = setup(() => jsonResponse(status, { status }));
    confirm();
    await waitFor(() => expect(result.current.mutation.isError).toBe(true));
    expect(refreshed()).toEqual(REFRESHED);
    expect(result.current.opened).toBe(true);
    expect(onDone).not.toHaveBeenCalled();
  });

  test("a busy database says nothing of the suggestion: nothing is read again, and it can be asked again", async () => {
    const { result, refreshed, confirm } = setup(() => jsonResponse(409, { type: "urn:hypatia:database-busy", status: 409, databases: ["billing"] }));
    confirm();
    await waitFor(() => expect(result.current.mutation.isError).toBe(true));
    expect(refreshed()).toEqual([]);
    expect(reopenIsOver(result.current.mutation.error)).toBe(false);
    expect(reopenRefusal(result.current.mutation.error, i18n.t)).toContain("“billing” is being imported or changed");
  });

  test("any other failure reads nothing again", async () => {
    const { result, refreshed, confirm } = setup(() => jsonResponse(500, { status: 500 }));
    confirm();
    await waitFor(() => expect(result.current.mutation.isError).toBe(true));
    expect(refreshed()).toEqual([]);
  });

  test("a refusal is said by its problem type, never with the server's words", () => {
    const say = (status: number, type?: string) => reopenRefusal(new ApiError(status, { type, detail: "secret words" }), i18n.t);
    expect(say(409, "urn:hypatia:suggestion-not-rejected")).toBe("Somebody has reopened this suggestion already.");
    expect(say(409, "urn:hypatia:suggestion-decided-again")).toBe(
      "Somebody has reopened this suggestion and rejected it again meanwhile. Close this and look at the newer rejection first.",
    );
    expect(say(409, "urn:hypatia:suggestion-end-gone")).toBe(
      "The other end of this link is no longer in the catalog, so the suggestion cannot wait again.",
    );
    expect(say(409, "urn:hypatia:suggestion-fact-waiting")).toBe(
      "The same key has another suggestion waiting about the same thing. Decide that one first.",
    );
    expect(say(404)).toBe("This suggestion no longer exists.");
    expect(say(409, "urn:hypatia:something-new")).not.toContain("secret");
    expect(say(500)).not.toContain("secret");
    expect(reopenRefusal(new TypeError("secret words"), i18n.t)).not.toContain("secret");
  });

  test("a second press is offered only where it could be answered another way", () => {
    const over = (status: number, type?: string) => reopenIsOver(new ApiError(status, { type }));
    expect(over(404)).toBe(true);
    expect(over(409, "urn:hypatia:suggestion-not-rejected")).toBe(true);
    expect(over(409, "urn:hypatia:suggestion-decided-again")).toBe(true);
    expect(over(409, "urn:hypatia:suggestion-end-gone")).toBe(false);
    expect(over(409, "urn:hypatia:suggestion-fact-waiting")).toBe(false);
    expect(over(409)).toBe(false);
    expect(reopenIsOver(new TypeError("no answer"))).toBe(false);
  });
});
