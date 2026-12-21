import { afterEach, describe, expect, test, vi } from "vitest";
import { act, renderHook, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import type { ReactNode } from "react";
import { suggestion } from "../test/suggestionFixtures";
import { jsonResponse, mockFetch } from "../test/http";
import { ApiError } from "../api/http";
import { useSuggestionDecisions, type RunProgress, type RunResult } from "./useSuggestionDecisions";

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

describe("useSuggestionDecisions: a run in batches", () => {
  afterEach(() => vi.unstubAllGlobals());

  const rowsOf = (count: number, from = 1) => Array.from({ length: count }, (_, index) => suggestion({ id: from + index }));
  const never = { shouldStop: () => false, onProgress: () => {} };

  /** A server that decides whatever it is sent, except the ids `skip` names; `failOn` makes that call (from 1) answer with a status. */
  function runSetup({
    skip = {},
    failOn,
    hold,
  }: { skip?: Record<number, string>; failOn?: { call: number; status: number }; hold?: Promise<void> } = {}) {
    const onDecided = vi.fn();
    const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    let call = 0;
    const respond = async (_url: string, init?: RequestInit) => {
      call++;
      if (call === 1) await hold;
      if (failOn?.call === call) return jsonResponse(failOn.status, { title: "No", status: failOn.status, detail: "Bad reason" });
      const { ids } = JSON.parse(String(init?.body)) as { ids: number[] };
      const left = ids.filter((id) => skip[id]);
      return jsonResponse(200, { decided: ids.length - left.length, changed: ids.length - left.length, skipped: left.map((id) => ({ id, why: skip[id] })) });
    };
    const fetchMock = mockFetch([
      { method: "POST", match: "/api/v1/suggestions/approve", respond },
      { method: "POST", match: "/api/v1/suggestions/reject", respond },
    ]);
    vi.stubGlobal("fetch", fetchMock);
    const wrapper = ({ children }: { children: ReactNode }) => <QueryClientProvider client={client}>{children}</QueryClientProvider>;
    const hook = renderHook(() => useSuggestionDecisions(onDecided), { wrapper });
    const invalidate = vi.spyOn(client, "invalidateQueries");
    return { ...hook, fetchMock, onDecided, invalidate };
  }
  const sentIds = (fetchMock: ReturnType<typeof runSetup>["fetchMock"]) =>
    fetchMock.mock.calls.map(([, init]) => (JSON.parse(String(init?.body)) as { ids: number[] }).ids);

  test("sends batches of at most 500 one after the other, reports once, refreshes the caches once", async () => {
    const { result, fetchMock, onDecided, invalidate } = runSetup();
    const progress: RunProgress[] = [];
    let outcome: RunResult | undefined;
    await act(async () => {
      outcome = await result.current.decideRun("reject", rowsOf(1203), "No", { ...never, onProgress: (p) => progress.push(p) });
    });
    expect(outcome?.outcome).toBe("done");
    expect(sentIds(fetchMock).map((ids) => ids.length)).toEqual([500, 500, 203]);
    expect(fetchMock.mock.calls.every(([url]) => url === "/api/v1/suggestions/reject")).toBe(true);
    // before each batch, and once more when the last was answered: then nothing is left to send but the refresh
    expect(progress.map((p) => [p.batch, p.batches, p.sent, p.of, p.done])).toEqual([
      [1, 3, 0, 1203, false],
      [2, 3, 500, 1203, false],
      [3, 3, 1000, 1203, false],
      [3, 3, 1203, 1203, true],
    ]);
    expect(result.current.report).toMatchObject({ kind: "reject", decided: 1203, changed: 1203, batches: 3, skipped: [], moreSkipped: 0 });
    expect(result.current.report?.run).toBeUndefined();
    expect(onDecided).toHaveBeenCalledTimes(1);
    expect(onDecided.mock.calls[0][0]).toHaveLength(1203);
    // the refresh is one round of the four prefixes, not one per batch
    expect(invalidate).toHaveBeenCalledTimes(4);
    expect(result.current.busy).toBe(false);
  });

  test("an approval sends only the ready rows, and the report names the others as not sent (the first 50, then a count)", async () => {
    const { result, fetchMock } = runSetup();
    const rows = [...rowsOf(10), ...Array.from({ length: 120 }, (_, index) => suggestion({ id: 100 + index, condition: "RIVAL" }))];
    await act(async () => {
      await result.current.decideRun("approve", rows, null, never);
    });
    expect(sentIds(fetchMock)).toEqual([rowsOf(10).map((row) => row.id)]);
    const report = result.current.report!;
    expect(report.decided).toBe(10);
    expect(report.skipped).toHaveLength(50);
    expect(report.moreSkipped).toBe(70);
    expect(report.skipped.every(({ why }) => why === "NEEDS_LOOK")).toBe(true);
  });

  test("rows the server left in any batch are named with its reason and are not counted as decided", async () => {
    const { result, onDecided } = runSetup({ skip: { 3: "RIVAL", 600: "CHANGED_SINCE" } });
    await act(async () => {
      await result.current.decideRun("approve", rowsOf(700), null, never);
    });
    const report = result.current.report!;
    expect(report.decided).toBe(698);
    expect(report.skipped.map(({ row, why }) => [row.id, why])).toEqual([[3, "RIVAL"], [600, "CHANGED_SINCE"]]);
    const [decided, left] = onDecided.mock.calls[0] as [number[], number[]];
    expect(decided).toHaveLength(698);
    expect(left).toEqual([3, 600]);
  });

  test("Stop ends the run before the next batch: what was sent is done, the rest waits, and the report says how many", async () => {
    const { result, fetchMock, invalidate } = runSetup();
    let stop = false;
    await act(async () => {
      await result.current.decideRun("reject", rowsOf(1203), null, {
        shouldStop: () => stop,
        onProgress: ({ sent }) => {
          if (sent === 500) stop = true; // pressed while the second batch was about to start
        },
      });
    });
    expect(sentIds(fetchMock)).toHaveLength(1);
    expect(result.current.report).toMatchObject({ decided: 500, batches: 1, run: { outcome: "stopped", left: 703, uncertain: 0 } });
    expect(invalidate).toHaveBeenCalledTimes(4);
  });

  test("a stop before the first batch sends nothing at all, and says so", async () => {
    const { result, fetchMock } = runSetup();
    await act(async () => {
      await result.current.decideRun("reject", rowsOf(10), null, { ...never, shouldStop: () => true });
    });
    expect(fetchMock).not.toHaveBeenCalled();
    expect(result.current.report).toMatchObject({ decided: 0, run: { outcome: "stopped", left: 10, uncertain: 0 } });
  });

  test("a failed batch ends the run: how many were decided before it, the rest waits, the caches are refreshed once", async () => {
    const { result, fetchMock, onDecided, invalidate } = runSetup({ failOn: { call: 2, status: 500 } });
    let outcome: RunResult | undefined;
    await act(async () => {
      outcome = await result.current.decideRun("approve", rowsOf(1203), null, never);
    });
    expect(outcome?.outcome).toBe("failed");
    expect(sentIds(fetchMock)).toHaveLength(2); // no third batch after the failure
    // the 203 rows of the batch that was never sent certainly wait; the 500 of the request that failed may have been decided
    expect(result.current.report).toMatchObject({ decided: 500, batches: 1, run: { outcome: "failed", left: 203, uncertain: 500 } });
    expect(result.current.report?.run?.error).toBeInstanceOf(ApiError);
    expect(onDecided.mock.calls[0][0]).toHaveLength(500);
    expect(invalidate).toHaveBeenCalledTimes(4);
    expect(result.current.busy).toBe(false);
  });

  test("when the last batch is the one that fails nothing was never sent: all of it is uncertain, and the progress still ends", async () => {
    const { result } = runSetup({ failOn: { call: 2, status: 500 } });
    const progress: RunProgress[] = [];
    await act(async () => {
      await result.current.decideRun("approve", rowsOf(700), null, { ...never, onProgress: (p) => progress.push(p) });
    });
    expect(result.current.report).toMatchObject({ decided: 500, run: { outcome: "failed", left: 0, uncertain: 200 } });
    expect(progress.at(-1)).toMatchObject({ sent: 500, of: 700, done: true });
  });

  test("a reason the server refuses at the first batch decides nothing, makes no report and is handed back for the field", async () => {
    const { result, invalidate, onDecided } = runSetup({ failOn: { call: 1, status: 400 } });
    let outcome: RunResult | undefined;
    await act(async () => {
      outcome = await result.current.decideRun("reject", rowsOf(600), "bad\u202e", never);
    });
    expect(outcome?.outcome).toBe("refused");
    expect(outcome?.error).toBeInstanceOf(ApiError);
    expect(result.current.report).toBeNull();
    expect(onDecided).not.toHaveBeenCalled();
    expect(invalidate).not.toHaveBeenCalled();
    expect(result.current.busy).toBe(false);
  });

  test("a second run, or a decision of ticked rows, while a run goes on does nothing", async () => {
    let release: () => void = () => {};
    const { result, fetchMock } = runSetup({ hold: new Promise<void>((resolve) => (release = resolve)) });
    let first: Promise<RunResult> = Promise.resolve({ outcome: "nothing" });
    act(() => {
      first = result.current.decideRun("reject", rowsOf(600), null, never);
    });
    // while the first batch is on its way
    await waitFor(() => expect(result.current.busy).toBe(true));
    let second: RunResult | undefined;
    let ticked = true;
    await act(async () => {
      second = await result.current.decideRun("reject", rowsOf(5, 9000), null, never);
      ticked = await result.current.decide("approve", rowsOf(2, 9100));
    });
    expect(second?.outcome).toBe("nothing");
    expect(ticked).toBe(false);
    release();
    await act(async () => {
      await first;
    });
    expect(sentIds(fetchMock).flat().every((id) => id < 9000)).toBe(true);
    expect(result.current.busy).toBe(false);
  });

  test("nothing to send is not a run: nothing approvable sends nothing and reports nothing", async () => {
    const { result, fetchMock } = runSetup();
    let outcome: RunResult | undefined;
    await act(async () => {
      outcome = await result.current.decideRun("approve", [suggestion({ id: 1, condition: "RIVAL" })], null, never);
    });
    expect(outcome?.outcome).toBe("nothing");
    expect(fetchMock).not.toHaveBeenCalled();
    expect(result.current.report).toBeNull();
  });
});
