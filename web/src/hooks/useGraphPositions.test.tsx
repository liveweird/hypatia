import { StrictMode, type ReactNode } from "react";
import { act, renderHook } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import type { GraphLevel } from "../api/graph";
import { GRAPH_POSITION_LIMIT_TYPE, type KeptGraphPosition } from "../api/graphPositions";
import { ApiError } from "../api/http";
import { notifyAuthChange } from "../auth";
import { jsonResponse, mockFetch } from "../test/http";
import { useGraphPositions } from "./useGraphPositions";

function deferred() {
  let resolve!: (response: Response) => void;
  const promise = new Promise<Response>((done) => {
    resolve = done;
  });
  return { promise, resolve };
}

const place = (assetId: number, x: number, y = 0, databaseId = 1): KeptGraphPosition => ({ assetId, databaseId, x, y });
const done = () => new Response(null, { status: 204 });
const broken = () => jsonResponse(500, {});

/** What the server answers next, and everything it was asked. */
const server = {
  kept: [] as KeptGraphPosition[],
  get: [] as (() => Response | Promise<Response>)[],
  post: [] as (() => Response | Promise<Response>)[],
  delete: [] as (() => Response | Promise<Response>)[],
};
let fetchMock: ReturnType<typeof mockFetch>;

const calls = () =>
  fetchMock.mock.calls.map(([url, init]) => ({
    method: init?.method ?? "GET",
    url,
    body: init?.body ? (JSON.parse(String(init.body)) as { level: string; positions: unknown[] }) : undefined,
  }));
const asked = (method: string) => calls().filter((call) => call.method === method);
const posted = () => asked("POST").map((call) => call.body!.positions);

/** Lets the time pass and everything that was waiting for it happen. */
const pass = (ms = 0) => act(() => vi.advanceTimersByTimeAsync(ms));

function open(client = new QueryClient(), level: GraphLevel = "TABLE") {
  const wrapper = ({ children }: { children: ReactNode }) => <QueryClientProvider client={client}>{children}</QueryClientProvider>;
  return renderHook(({ at }) => useGraphPositions(at), { wrapper, initialProps: { at: level } });
}

async function opened(client?: QueryClient) {
  const hook = open(client);
  await pass();
  expect(hook.result.current.phase).toBe("ready");
  return hook;
}

const token = (sid: string) => `header.${btoa(JSON.stringify({ sid }))}.signature`;

beforeEach(() => {
  vi.useFakeTimers();
  localStorage.setItem("hypatia.auth.userId", "9");
  Object.assign(server, { kept: [], get: [], post: [], delete: [] });
  fetchMock = mockFetch([
    {
      match: "/api/v1/graph/positions",
      respond: () => server.get.shift()?.() ?? jsonResponse(200, { level: "TABLE", positions: server.kept }),
    },
    { method: "POST", match: "/api/v1/graph/positions", respond: () => server.post.shift()?.() ?? done() },
    { method: "DELETE", match: "/api/v1/graph/positions", respond: () => server.delete.shift()?.() ?? done() },
  ]);
  vi.stubGlobal("fetch", fetchMock);
});

afterEach(() => {
  vi.useRealTimers();
  vi.unstubAllGlobals();
});

describe("reading", () => {
  test("reads the level's positions once, by asset", async () => {
    server.kept = [place(10, 1), place(11, -2, -3)];
    const { result } = await opened();
    expect([...result.current.positions]).toEqual([
      [10, place(10, 1)],
      [11, place(11, -2, -3)],
    ]);
    expect(calls().map((call) => call.url)).toEqual(["/api/v1/graph/positions?level=TABLE"]);
  });

  test("reads once under StrictMode, which mounts everything twice", async () => {
    const client = new QueryClient();
    const wrapper = ({ children }: { children: ReactNode }) => (
      <StrictMode>
        <QueryClientProvider client={client}>{children}</QueryClientProvider>
      </StrictMode>
    );
    const { result } = renderHook(() => useGraphPositions("TABLE"), { wrapper });
    await pass(1);
    expect(result.current.phase).toBe("ready");
    expect(calls()).toHaveLength(1);
  });

  test("a failed read allows no move and no reset, and is tried again only when asked", async () => {
    server.get = [broken];
    const client = new QueryClient();
    const first = open(client);
    await pass();
    expect(first.result.current.phase).toBe("loadError");
    expect(first.result.current.loadError).toBeInstanceOf(ApiError);

    act(() => {
      first.result.current.keep([place(10, 5)]);
      first.result.current.reset([1]);
    });
    await pass(1000);
    first.unmount();
    const { result } = open(client);
    await pass();
    expect(result.current.phase).toBe("loadError");
    expect(calls()).toHaveLength(1);

    act(() => result.current.retryLoad());
    await pass();
    expect(result.current.phase).toBe("ready");
    expect(result.current.positions.size).toBe(0);
    expect(calls()).toHaveLength(2);
  });
});

describe("saving", () => {
  test("joins a run of moves into one request, 600 ms after the last", async () => {
    const { result } = await opened();
    act(() => result.current.keep([place(10, 1), place(11, 2)]));
    await pass(400);
    act(() => result.current.keep([place(10, 3)]));
    await pass(599);
    expect(posted()).toEqual([]);
    expect(result.current.positions.get(10)).toEqual(place(10, 3));
    await pass(1);
    expect(asked("POST")).toEqual([
      {
        method: "POST",
        url: "/api/v1/graph/positions",
        body: {
          level: "TABLE",
          positions: [
            { assetId: 10, x: 3, y: 0 },
            { assetId: 11, x: 2, y: 0 },
          ],
        },
      },
    ]);
  });

  test("sends only what changed", async () => {
    server.kept = [place(10, 1), place(11, 2)];
    const { result } = await opened();
    act(() => result.current.keep([place(10, 1), place(11, 2)]));
    await pass(1000);
    expect(posted()).toEqual([]);
    act(() => result.current.keep([place(10, 1), place(11, 7)]));
    await pass(600);
    expect(posted()).toEqual([[{ assetId: 11, x: 7, y: 0 }]]);
  });

  test("a box moved while its save is on the way is sent again with the newer place", async () => {
    const first = deferred();
    server.post = [() => first.promise];
    const { result } = await opened();
    act(() => result.current.keep([place(10, 1), place(11, 1)]));
    await pass(600);
    act(() => result.current.keep([place(10, 2)]));
    await pass(2000);
    // One request at a time.
    expect(posted()).toHaveLength(1);
    await act(async () => first.resolve(done()));
    await pass();
    expect(posted()[1]).toEqual([{ assetId: 10, x: 2, y: 0 }]);
    await pass(2000);
    expect(posted()).toHaveLength(2);
    expect(result.current.positions.get(10)).toEqual(place(10, 2));
  });

  test("a move still being waited for is not sent early when the request before it ends", async () => {
    const first = deferred();
    server.post = [() => first.promise];
    const { result } = await opened();
    act(() => result.current.keep([place(10, 1)]));
    await pass(600);
    act(() => result.current.keep([place(10, 2)]));
    await act(async () => first.resolve(done()));
    await pass(599);
    expect(posted()).toHaveLength(1);
    await pass(1);
    expect(posted()[1]).toEqual([{ assetId: 10, x: 2, y: 0 }]);
  });

  test("a failed save keeps the places and what is moved later, and sends them when asked", async () => {
    server.post = [broken];
    const { result } = await opened();
    act(() => result.current.keep([place(10, 1)]));
    await pass(600);
    expect(result.current.saveError).toBeInstanceOf(ApiError);
    act(() => result.current.keep([place(11, 2)]));
    await pass(5000);
    expect(posted()).toHaveLength(1);
    expect(result.current.positions.get(10)).toEqual(place(10, 1));

    act(() => result.current.retrySave());
    await pass();
    expect(result.current.saveError).toBeNull();
    expect(posted()[1]).toEqual([
      { assetId: 10, x: 1, y: 0 },
      { assetId: 11, x: 2, y: 0 },
    ]);
  });

  test("says which refusal it was when as many are kept as may be, and keeps the boxes where they are", async () => {
    server.post = [() => jsonResponse(409, { type: GRAPH_POSITION_LIMIT_TYPE })];
    const { result } = await opened();
    act(() => result.current.keep([place(10, 1)]));
    await pass(600);
    expect((result.current.saveError as ApiError).type).toBe(GRAPH_POSITION_LIMIT_TYPE);
    expect(result.current.positions.get(10)).toEqual(place(10, 1));
    await pass(60_000);
    expect(posted()).toHaveLength(1);
  });

  test("sends more than 500 in one request after another", async () => {
    const first = deferred();
    server.post = [() => first.promise];
    const { result } = await opened();
    act(() => result.current.keep(Array.from({ length: 1201 }, (_, i) => place(i + 1, i))));
    await pass(600);
    expect(posted().map((positions) => positions.length)).toEqual([500]);
    await act(async () => first.resolve(done()));
    await pass();
    expect(posted().map((positions) => positions.length)).toEqual([500, 500, 201]);
  });

  test("sends what was moved after the page was left, and reads again on the next visit", async () => {
    const client = new QueryClient();
    const first = await opened(client);
    act(() => first.result.current.keep([place(10, 1)]));
    first.unmount();
    await pass(600);
    expect(posted()).toEqual([[{ assetId: 10, x: 1, y: 0 }]]);
    // With nothing left to do it goes.
    await pass(1);

    server.kept = [place(10, 40)];
    const { result } = await opened(client);
    expect(asked("GET")).toHaveLength(2);
    expect(result.current.positions.get(10)).toEqual(place(10, 40));
  });

  test("shows a failed save again to one who comes back", async () => {
    server.post = [broken];
    const client = new QueryClient();
    const first = await opened(client);
    act(() => first.result.current.keep([place(10, 1)]));
    first.unmount();
    await pass(600);
    const { result } = open(client);
    await pass();
    expect(result.current.saveError).toBeInstanceOf(ApiError);
    expect(result.current.positions.get(10)).toEqual(place(10, 1));
    expect(asked("GET")).toHaveLength(1);
  });

  test("each level has its own, and changing the level sends what was moved at the other", async () => {
    const hook = await opened();
    act(() => hook.result.current.keep([place(10, 1)]));
    hook.rerender({ at: "SCHEMA" });
    await pass(600);
    expect(asked("GET").map((call) => call.url)).toEqual(["/api/v1/graph/positions?level=TABLE", "/api/v1/graph/positions?level=SCHEMA"]);
    expect(asked("POST").map((call) => call.body!.level)).toEqual(["TABLE"]);
  });
});

describe("telling whoever moved that the server has it", () => {
  test("tells once, when the save has succeeded, also after a failed one", async () => {
    server.post = [broken];
    const { result } = await opened();
    const saved = vi.fn();
    act(() => result.current.keep([place(10, 1), place(11, 2)], saved));
    await pass(600);
    expect(saved).not.toHaveBeenCalled();
    act(() => result.current.retrySave());
    await pass();
    expect(saved).toHaveBeenCalledTimes(1);
    act(() => result.current.keep([place(10, 5)]));
    await pass(600);
    expect(saved).toHaveBeenCalledTimes(1);
  });

  test("waits for the newer place of a box moved while its save was on the way", async () => {
    const first = deferred();
    server.post = [() => first.promise];
    const { result } = await opened();
    const saved = vi.fn();
    act(() => result.current.keep([place(10, 1)], saved));
    await pass(600);
    act(() => result.current.keep([place(10, 2)]));
    await act(async () => first.resolve(done()));
    expect(saved).not.toHaveBeenCalled();
    await pass(600);
    expect(saved).toHaveBeenCalledTimes(1);
  });

  test("says nothing of what a reset took back before the server had it", async () => {
    server.post = [broken];
    const { result } = await opened();
    const saved = vi.fn();
    act(() => result.current.keep([place(10, 1)], saved));
    await pass(600);
    act(() => result.current.reset([1]));
    await pass(600);
    expect(saved).not.toHaveBeenCalled();
  });
});

describe("back to automatic", () => {
  const two = () => [place(10, 1, 0, 1), place(20, 2, 0, 2)];

  test("forgets the named databases at once and counts the reset", async () => {
    server.kept = two();
    const { result } = await opened();
    act(() => result.current.reset([1]));
    expect([...result.current.positions.keys()]).toEqual([20]);
    expect(result.current.resets).toBe(1);
    await pass();
    expect(asked("DELETE").map((call) => call.url)).toEqual(["/api/v1/graph/positions?level=TABLE&databaseId=1"]);
  });

  test("never sends a move that was waiting, and still sends another database's", async () => {
    const { result } = await opened();
    act(() => result.current.keep(two()));
    act(() => result.current.reset([1]));
    await pass(600);
    expect(posted()).toEqual([[{ assetId: 20, x: 2, y: 0 }]]);
  });

  test("waits for the save on the way, so that it cannot bring the arrangement back", async () => {
    const first = deferred();
    server.post = [() => first.promise];
    const { result } = await opened();
    act(() => result.current.keep([place(10, 1)]));
    await pass(600);
    act(() => result.current.keep([place(10, 2)]));
    act(() => result.current.reset([1]));
    await pass(2000);
    expect(asked("DELETE")).toEqual([]);
    await act(async () => first.resolve(done()));
    await pass(2000);
    expect(calls().map((call) => call.method)).toEqual(["GET", "POST", "DELETE"]);
    expect(result.current.positions.size).toBe(0);
  });

  test("goes even when the save on the way fails, and leaves nothing to try again", async () => {
    const first = deferred();
    server.post = [() => first.promise];
    const { result } = await opened();
    act(() => result.current.keep([place(10, 1)]));
    await pass(600);
    act(() => result.current.reset([1]));
    await act(async () => first.resolve(broken()));
    await pass();
    expect(calls().map((call) => call.method)).toEqual(["GET", "POST", "DELETE"]);
    expect(result.current.saveError).toBeNull();
  });

  test("keeps a box dropped after it, sending that once the reset is done", async () => {
    const forgetting = deferred();
    server.delete = [() => forgetting.promise];
    server.kept = two();
    const { result } = await opened();
    act(() => result.current.reset([1]));
    act(() => result.current.keep([place(10, 9)]));
    await pass(600);
    expect(posted()).toEqual([]);
    await act(async () => forgetting.resolve(done()));
    await pass();
    expect(posted()).toEqual([[{ assetId: 10, x: 9, y: 0 }]]);
  });

  test("is sent while saves are paused, which stay paused for what is left", async () => {
    server.post = [broken];
    const { result } = await opened();
    act(() => result.current.keep(two()));
    await pass(600);
    act(() => result.current.reset([1]));
    await pass(600);
    expect(asked("DELETE")).toHaveLength(1);
    expect(posted()).toHaveLength(1);
    expect(result.current.saveError).toBeInstanceOf(ApiError);
    act(() => result.current.retrySave());
    await pass();
    expect(posted()[1]).toEqual([{ assetId: 20, x: 2, y: 0 }]);
  });

  test("clears the failure when it takes back everything that was not saved", async () => {
    server.post = [broken];
    const { result } = await opened();
    act(() => result.current.keep([place(10, 1)]));
    await pass(600);
    act(() => result.current.reset([1]));
    await pass();
    expect(result.current.saveError).toBeNull();
  });

  test("a failed reset waits for Retry and goes before the moves made since", async () => {
    server.delete = [broken];
    server.kept = two();
    const { result } = await opened();
    act(() => result.current.reset([1]));
    await pass();
    expect(result.current.saveError).toBeInstanceOf(ApiError);
    act(() => result.current.keep([place(10, 9)]));
    await pass(2000);
    expect(calls().map((call) => call.method)).toEqual(["GET", "DELETE"]);
    act(() => result.current.retrySave());
    await pass();
    expect(calls().map((call) => call.method)).toEqual(["GET", "DELETE", "DELETE", "POST"]);
    expect(result.current.saveError).toBeNull();
  });

  test("is done when the server kept nothing there", async () => {
    server.delete = [() => jsonResponse(404, {})];
    const { result } = await opened();
    act(() => result.current.reset([1]));
    await pass();
    expect(result.current.saveError).toBeNull();
  });

  test("names at most 100 databases in one request", async () => {
    const { result } = await opened();
    act(() => result.current.reset(Array.from({ length: 101 }, (_, i) => i + 1)));
    await pass();
    const named = asked("DELETE").map((call) => new URL(call.url, "http://x").searchParams.getAll("databaseId").length);
    expect(named).toEqual([100, 1]);
  });
});

describe("another login", () => {
  test("discards what was waiting to be sent and reads the new account's", async () => {
    localStorage.setItem("hypatia.auth.token", token("a"));
    server.kept = [place(10, 1)];
    const { result } = await opened();
    act(() => result.current.keep([place(10, 5)]));

    server.kept = [place(30, 3, 3, 3)];
    localStorage.setItem("hypatia.auth.userId", "10");
    localStorage.setItem("hypatia.auth.token", token("b"));
    act(() => notifyAuthChange());
    await pass(1000);
    expect(posted()).toEqual([]);
    expect([...result.current.positions.keys()]).toEqual([30]);
    expect(result.current.phase).toBe("ready");
  });

  test("is noticed before a waiting move is sent, even with no word of it", async () => {
    localStorage.setItem("hypatia.auth.token", token("a"));
    const { result } = await opened();
    act(() => result.current.keep([place(10, 5)]));
    localStorage.setItem("hypatia.auth.token", token("b"));
    await pass(600);
    expect(posted()).toEqual([]);
  });

  test("ignores a read of the former login that ends late, and a page still loading reads again", async () => {
    const stale = deferred();
    server.get = [() => stale.promise];
    localStorage.setItem("hypatia.auth.token", token("a"));
    const { result } = open();
    await pass();
    server.kept = [place(30, 3)];
    localStorage.setItem("hypatia.auth.token", token("b"));
    act(() => notifyAuthChange());
    await pass(1);
    expect([...result.current.positions.keys()]).toEqual([30]);
    await act(async () => stale.resolve(jsonResponse(200, { level: "TABLE", positions: [place(99, 9)] })));
    await pass();
    expect([...result.current.positions.keys()]).toEqual([30]);
  });

  test("a cleared query cache drops what was held, and a mounted page reads again", async () => {
    const client = new QueryClient();
    const { result } = await opened(client);
    act(() => client.clear());
    await pass(1);
    expect(asked("GET")).toHaveLength(2);
    expect(result.current.phase).toBe("ready");
  });

  test("with nobody signed in nothing is read and nothing is taken", async () => {
    localStorage.removeItem("hypatia.auth.userId");
    const { result } = open();
    act(() => {
      result.current.keep([place(10, 1)]);
      result.current.reset([1]);
      result.current.retryLoad();
      result.current.retrySave();
    });
    await pass(1000);
    expect(calls()).toEqual([]);
    expect(result.current.phase).toBe("loading");
  });
});
