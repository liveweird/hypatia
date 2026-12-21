import { type ReactNode } from "react";
import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { act, renderHook, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { useWaitingSuggestionCounts } from "./useWaitingSuggestionCounts";
import { jsonResponse, mockFetch } from "../test/http";

let answer: Array<{ assetId: number; pending: number }> = [];
let fail = false;

function render(ids: number[]) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const wrapper = ({ children }: { children: ReactNode }) => <QueryClientProvider client={queryClient}>{children}</QueryClientProvider>;
  return { queryClient, ...renderHook(({ ids: asked }) => useWaitingSuggestionCounts(asked), { wrapper, initialProps: { ids } }) };
}

const urls = () => vi.mocked(fetch).mock.calls.map(([url]) => String(url));

describe("useWaitingSuggestionCounts", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
    answer = [
      { assetId: 3, pending: 2 },
      { assetId: 5, pending: 0 },
    ];
    fail = false;
    vi.stubGlobal(
      "fetch",
      mockFetch([
        {
          match: "/api/v1/suggestions/counts",
          respond: () => (fail ? jsonResponse(500, { title: "x" }) : jsonResponse(200, { items: answer })),
        },
      ]),
    );
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("asks once for the ids of the page, each once and in order, and keeps only what waits", async () => {
    const { result } = render([5, 3, 3]);
    expect(result.current.size).toBe(0);
    await waitFor(() => expect(result.current.get(3)).toBe(2));
    expect(result.current.has(5)).toBe(false);
    expect(urls()).toEqual(["/api/v1/suggestions/counts?assetId=3&assetId=5"]);
  });

  test("asks nothing for an empty page", async () => {
    const { result } = render([]);
    expect(result.current.size).toBe(0);
    expect(urls()).toEqual([]);
  });

  test("shows nothing of an id that was not asked", async () => {
    answer = [{ assetId: 9, pending: 4 }];
    const { result } = render([3]);
    await waitFor(() => expect(urls()).toHaveLength(1));
    expect(result.current.size).toBe(0);
  });

  test("a failure is no badge, never an error", async () => {
    fail = true;
    const { result } = render([3]);
    await waitFor(() => expect(urls()).toHaveLength(1));
    expect(result.current.size).toBe(0);
  });

  test("asks again after the assets prefix is invalidated, which a decision and a hand edit both do", async () => {
    const { result, queryClient } = render([3]);
    await waitFor(() => expect(result.current.get(3)).toBe(2));
    answer = [{ assetId: 3, pending: 1 }];
    await act(() => queryClient.invalidateQueries({ queryKey: ["assets"] }));
    await waitFor(() => expect(result.current.get(3)).toBe(1));
    answer = [];
    await act(() => queryClient.invalidateQueries({ queryKey: ["assets"] }));
    await waitFor(() => expect(result.current.size).toBe(0));
  });

  test("the rows of the next page are asked for with their own ids", async () => {
    const { result, rerender } = render([3]);
    await waitFor(() => expect(result.current.get(3)).toBe(2));
    answer = [{ assetId: 8, pending: 6 }];
    rerender({ ids: [8] });
    await waitFor(() => expect(result.current.get(8)).toBe(6));
    expect(result.current.has(3)).toBe(false);
    expect(urls()).toEqual(["/api/v1/suggestions/counts?assetId=3", "/api/v1/suggestions/counts?assetId=8"]);
  });
});
