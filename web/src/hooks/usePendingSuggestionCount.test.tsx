import { type ReactNode } from "react";
import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { act, renderHook, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { SUGGESTIONS_KEY, usePendingSuggestionCount } from "./usePendingSuggestionCount";
import { jsonResponse, mockFetch } from "../test/http";

let total = 5;
let fail = false;

function render() {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const wrapper = ({ children }: { children: ReactNode }) => <QueryClientProvider client={queryClient}>{children}</QueryClientProvider>;
  return { queryClient, ...renderHook(() => usePendingSuggestionCount(), { wrapper }) };
}

describe("usePendingSuggestionCount", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
    total = 5;
    fail = false;
    vi.stubGlobal(
      "fetch",
      mockFetch([
        {
          match: "/api/v1/suggestions",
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

  test("is zero until the count is known, then the total of the page of one", async () => {
    const { result } = render();
    expect(result.current).toBe(0);
    await waitFor(() => expect(result.current).toBe(5));
  });

  test("asks for the cheapest order, since only the total is read", async () => {
    const { result } = render();
    await waitFor(() => expect(result.current).toBe(5));
    const urls = vi.mocked(fetch).mock.calls.map(([url]) => String(url));
    expect(urls).toEqual(["/api/v1/suggestions?status=PENDING&page=1&pageSize=1&sort=id"]);
  });

  test("asks again every minute", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const { result } = render();
    await waitFor(() => expect(result.current).toBe(5));
    total = 7;
    await act(() => vi.advanceTimersByTimeAsync(60_000));
    await waitFor(() => expect(result.current).toBe(7));
  });

  test("asks again after any query of the suggestions prefix is invalidated, a decision's way", async () => {
    const { result, queryClient } = render();
    await waitFor(() => expect(result.current).toBe(5));
    total = 2;
    await act(() => queryClient.invalidateQueries({ queryKey: [SUGGESTIONS_KEY] }));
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
    await waitFor(() => expect(vi.mocked(fetch).mock.calls.length).toBeGreaterThan(2));
    expect(second.result.current).toBe(0);
  });
});
