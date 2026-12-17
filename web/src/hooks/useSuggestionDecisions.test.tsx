import { afterEach, describe, expect, test, vi } from "vitest";
import { act, renderHook, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import type { ReactNode } from "react";
import { suggestion } from "../test/suggestionFixtures";
import { jsonResponse, mockFetch } from "../test/http";
import { useSuggestionDecisions } from "./useSuggestionDecisions";

const ready = suggestion({ id: 1 });
const ready2 = suggestion({ id: 2 });
const rival = suggestion({ id: 3, condition: "RIVAL" });

function setup(onDecided = vi.fn(), decision = { decided: 2, changed: 2, skipped: [] as Array<{ id: number; why: string }> }) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const fetchMock = mockFetch([
    { method: "POST", match: "/api/v1/suggestions/approve", respond: () => jsonResponse(200, decision) },
    { method: "POST", match: "/api/v1/suggestions/reject", respond: () => jsonResponse(200, decision) },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  const wrapper = ({ children }: { children: ReactNode }) => <QueryClientProvider client={client}>{children}</QueryClientProvider>;
  const hook = renderHook(() => useSuggestionDecisions(onDecided), { wrapper });
  return { ...hook, client, fetchMock, onDecided };
}
const bodies = (fetchMock: ReturnType<typeof setup>["fetchMock"]) =>
  fetchMock.mock.calls.map(([url, init]) => ({ url, body: JSON.parse(String(init?.body)) as Record<string, unknown> }));

describe("useSuggestionDecisions", () => {
  afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
  });

  test("an approval sends only the rows that are ready, and the report names the others as not sent", async () => {
    const { result, fetchMock, onDecided } = setup();
    let taken = false;
    await act(async () => {
      taken = await result.current.decide("approve", [ready, rival, ready2]);
    });
    expect(taken).toBe(true);
    expect(bodies(fetchMock)).toEqual([{ url: "/api/v1/suggestions/approve", body: { ids: [1, 2] } }]);
    expect(result.current.report?.decided).toBe(2);
    expect(result.current.report?.skipped.map(({ row, why }) => [row.id, why])).toEqual([[3, "NEEDS_LOOK"]]);
    expect(onDecided).toHaveBeenCalledWith([1, 2], [3]);
  });

  test("nothing ready sends nothing at all", async () => {
    const { result, fetchMock } = setup();
    let taken = true;
    await act(async () => {
      taken = await result.current.decide("approve", [rival]);
    });
    expect(taken).toBe(false);
    expect(fetchMock).not.toHaveBeenCalled();
    expect(result.current.report).toBeNull();
  });

  test("a rejection sends every row, whatever its condition", async () => {
    const { result, fetchMock } = setup();
    await act(async () => {
      await result.current.decide("reject", [ready, rival], "No");
    });
    expect(bodies(fetchMock)).toEqual([{ url: "/api/v1/suggestions/reject", body: { ids: [1, 3], reason: "No" } }]);
  });

  test("the rows the server left are named with its reason, and are not counted as decided", async () => {
    const { result, onDecided } = setup(vi.fn(), { decided: 1, changed: 1, skipped: [{ id: 2, why: "RIVAL" }] });
    await act(async () => {
      await result.current.decide("approve", [ready, ready2]);
    });
    expect(onDecided).toHaveBeenCalledWith([1], [2]);
    expect(result.current.report?.skipped.map(({ row, why }) => [row.id, why])).toEqual([[2, "RIVAL"]]);
  });

  test("a second decision while one runs does nothing, and busy covers the refresh that follows", async () => {
    const { result, fetchMock, client } = setup();
    const releases: Array<() => void> = [];
    vi.spyOn(client, "invalidateQueries").mockImplementation(() => new Promise<void>((resolve) => releases.push(resolve)));
    let first: Promise<boolean> = Promise.resolve(false);
    act(() => {
      first = result.current.decide("approve", [ready]);
    });
    // the request is answered, the refresh is not: still busy, and a second press is refused
    await waitFor(() => expect(result.current.report).not.toBeNull());
    expect(result.current.busy).toBe(true);
    let second = true;
    await act(async () => {
      second = await result.current.decide("approve", [ready2]);
    });
    expect(second).toBe(false);
    expect(fetchMock).toHaveBeenCalledTimes(1);
    await act(async () => {
      releases.forEach((release) => release());
      await first;
    });
    await waitFor(() => expect(result.current.busy).toBe(false));
  });

  test("a refresh that hangs does not block for good", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const { result, client } = setup();
    vi.spyOn(client, "invalidateQueries").mockImplementation(() => new Promise<void>(() => undefined));
    let first: Promise<boolean> = Promise.resolve(false);
    act(() => {
      first = result.current.decide("approve", [ready]);
    });
    await waitFor(() => expect(result.current.report).not.toBeNull());
    expect(result.current.busy).toBe(true);
    await act(async () => {
      await vi.advanceTimersByTimeAsync(9000);
      await first;
    });
    expect(await first).toBe(true);
    expect(result.current.busy).toBe(false);
    expect(result.current.error).toBeNull();
  });

  test("a refresh that fails is not a failed decision", async () => {
    const { result, client } = setup();
    vi.spyOn(client, "invalidateQueries").mockRejectedValue(new Error("offline"));
    let taken = false;
    await act(async () => {
      taken = await result.current.decide("approve", [ready]);
    });
    expect(taken).toBe(true);
    expect(result.current.error).toBeNull();
    expect(result.current.busy).toBe(false);
  });

  test("a failed request is kept as the error until it is cleared, and nothing is reported", async () => {
    const { result, fetchMock } = setup();
    fetchMock.mockImplementationOnce(async () => jsonResponse(500, { title: "Internal", status: 500 }));
    let taken = true;
    await act(async () => {
      taken = await result.current.decide("approve", [ready]);
    });
    expect(taken).toBe(false);
    expect(result.current.error).not.toBeNull();
    expect(result.current.report).toBeNull();
    act(() => result.current.clearError());
    expect(result.current.error).toBeNull();
  });
});
