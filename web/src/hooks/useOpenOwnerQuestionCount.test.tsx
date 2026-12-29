import { type ReactNode } from "react";
import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { act, renderHook, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { useOpenOwnerQuestionCount } from "./useOpenOwnerQuestionCount";
import { OWNER_QUESTIONS_KEY } from "./useOwnerAnswer";
import { jsonResponse, mockFetch } from "../test/http";
import { toadieSettings } from "../test/assetFixtures";

let total = 5;
let fail = false;
let read = true;

function render() {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const wrapper = ({ children }: { children: ReactNode }) => <QueryClientProvider client={queryClient}>{children}</QueryClientProvider>;
  return { queryClient, ...renderHook(() => useOpenOwnerQuestionCount(), { wrapper }) };
}

const asked = () =>
  vi
    .mocked(fetch)
    .mock.calls.map(([url]) => String(url))
    .filter((url) => url.startsWith("/api/v1/owner-questions"));

describe("useOpenOwnerQuestionCount", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
    total = 5;
    fail = false;
    read = true;
    vi.stubGlobal(
      "fetch",
      mockFetch([
        { match: "/api/v1/toadie", respond: () => jsonResponse(200, toadieSettings(null, { enabled: read })) },
        {
          match: "/api/v1/owner-questions",
          respond: () => (fail ? jsonResponse(500, { title: "x" }) : jsonResponse(200, { items: [], page: 1, pageSize: 1, total })),
        },
      ]),
    );
  });
  afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("is zero until the count is known, then the total of a page of one of those to decide", async () => {
    const { result } = render();
    expect(result.current).toBe(0);
    await waitFor(() => expect(result.current).toBe(5));
    expect(asked()).toEqual(["/api/v1/owner-questions?state=OPEN&page=1&pageSize=1"]);
  });

  test("asks nothing where Toadie is not read", async () => {
    read = false;
    const { result, queryClient } = render();
    await waitFor(() => expect(queryClient.getQueryData(["toadie"])).toBeDefined());
    await act(() => queryClient.invalidateQueries({ queryKey: ["assets"] }));
    expect(result.current).toBe(0);
    expect(asked()).toEqual([]);
  });

  test("shows nothing of what it counted before reading was switched off", async () => {
    const { result, queryClient } = render();
    await waitFor(() => expect(result.current).toBe(5));
    read = false;
    await act(() => queryClient.invalidateQueries({ queryKey: ["toadie"] }));
    await waitFor(() => expect(result.current).toBe(0));
  });

  test("asks again every minute", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const { result } = render();
    await waitFor(() => expect(result.current).toBe(5));
    total = 7;
    await act(() => vi.advanceTimersByTimeAsync(60_000));
    await waitFor(() => expect(result.current).toBe(7));
  });

  test("its key is under the assets and is not the list's: reading the assets again counts again", async () => {
    const { result, queryClient } = render();
    await waitFor(() => expect(result.current).toBe(5));
    // The list's key has its filters, its page and its size where the count's has one word.
    expect(queryClient.getQueryData([...OWNER_QUESTIONS_KEY, { state: "OPEN" }, 1, 1])).toBeUndefined();
    expect(queryClient.getQueryCache().findAll({ queryKey: OWNER_QUESTIONS_KEY }).map((query) => query.queryKey)).toEqual([
      [...OWNER_QUESTIONS_KEY, "openCount"],
    ]);
    total = 2;
    await act(() => queryClient.invalidateQueries({ queryKey: ["assets"] }));
    await waitFor(() => expect(result.current).toBe(2));
  });

  test("keeps what it knew when a later answer fails, and stays zero when the first one does", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const { result } = render();
    await waitFor(() => expect(result.current).toBe(5));
    fail = true;
    await act(() => vi.advanceTimersByTimeAsync(60_000));
    expect(result.current).toBe(5);
    const second = render();
    await waitFor(() => expect(asked().length).toBeGreaterThan(2));
    expect(second.result.current).toBe(0);
  });
});
