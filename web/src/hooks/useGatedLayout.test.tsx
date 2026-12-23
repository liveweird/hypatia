import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { useCallback } from "react";
import { act, renderHook } from "@testing-library/react";
import { FakeWorker } from "../test/fakeWorker";
import { LARGE_GRAPH_NODES, type LayoutRequest } from "../utils/graphLayout";
import { useGatedLayout, type LayoutGate } from "./useGatedLayout";
import { LAYOUT_DEADLINE_MS } from "./useGraphLayoutWorker";

interface Picture {
  name: string;
  count: number;
}

const small = (name: string): Picture => ({ name, count: 2 });
const large = (name: string): Picture => ({ name, count: LARGE_GRAPH_NODES + 1 });

/** The last job's answer to "show everything" is part of what it was asked for. */
function mount(initial: Picture) {
  return renderHook(
    ({ picture }) => {
      const build = useCallback(
        (showAll: boolean): { request: LayoutRequest; picture: Picture; showAll: boolean } => ({
          request: { nodes: [{ id: picture.name, cluster: "c" }], edges: [] },
          picture,
          showAll,
        }),
        [picture],
      );
      return useGatedLayout(picture, picture.count, build);
    },
    { initialProps: { picture: initial } },
  );
}

const worker = (): FakeWorker => FakeWorker.instances.at(-1)!;
const posted = () => FakeWorker.instances.flatMap((instance) => instance.posted);

function showAll(gate: LayoutGate | null) {
  if (gate?.kind !== "large") throw new Error(`expected the gate that asks, not ${gate?.kind}`);
  act(() => gate.onShowAll());
}

describe("useGatedLayout", () => {
  beforeEach(() => {
    FakeWorker.reset();
    vi.stubGlobal("Worker", FakeWorker);
  });

  afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
  });

  test("computing until the first layout is there, then no gate", () => {
    const picture = small("a");
    const { result } = mount(picture);

    expect(result.current).toEqual({ drawn: null, gate: { kind: "computing" } });
    act(() => worker().answer());

    expect(result.current.gate).toBeNull();
    expect(result.current.drawn?.source).toMatchObject({ picture, showAll: false });
  });

  test("the previous layout stays, with no gate, while the next one is pending", () => {
    const first = small("a");
    const second = small("b");
    const { result, rerender } = mount(first);
    act(() => worker().answer());

    rerender({ picture: second });

    expect(result.current.gate).toBeNull();
    expect(result.current.drawn?.source.picture).toBe(first);
    act(() => worker().answer());
    expect(result.current.drawn?.source.picture).toBe(second);
  });

  test("above the threshold it asks first and lays nothing out", () => {
    const { result } = mount(large("a"));

    expect(result.current.gate?.kind).toBe("large");
    expect(result.current.drawn).toBeNull();
    expect(posted()).toHaveLength(0);
  });

  test("at the threshold it does not ask", () => {
    const { result } = mount({ name: "a", count: LARGE_GRAPH_NODES });
    expect(result.current.gate?.kind).toBe("computing");
  });

  test("\"show everything\" holds for that subject, and another subject is asked about again", () => {
    const first = large("a");
    const { result, rerender } = mount(first);
    showAll(result.current.gate);

    expect(result.current.gate?.kind).toBe("computing");
    act(() => worker().answer());
    expect(result.current.drawn?.source).toMatchObject({ picture: first, showAll: true });

    rerender({ picture: large("b") });
    expect(result.current.gate?.kind).toBe("large");
    expect(result.current.drawn).toBeNull();
    expect(posted()).toHaveLength(1);
  });

  test("a layout that fails after \"show everything\" is too large, with nothing to retry", () => {
    const { result } = mount(large("a"));
    showAll(result.current.gate);
    act(() => worker().reply({ id: worker().posted[0].id, error: "boom" }));

    expect(result.current.gate).toEqual({ kind: "tooLarge" });
  });

  test("below the threshold a failed layout can be retried", () => {
    const { result } = mount(small("a"));
    act(() => worker().reply({ id: worker().posted[0].id, error: "boom" }));

    const gate = result.current.gate;
    expect(gate).toMatchObject({ kind: "failed", timedOut: false });
    if (gate?.kind !== "failed") return;
    act(() => gate.onRetry());
    expect(result.current.gate?.kind).toBe("computing");
    act(() => worker().answer());
    expect(result.current.gate).toBeNull();
  });

  test("a layout that takes too long says so", () => {
    vi.useFakeTimers();
    const { result } = mount(small("a"));
    act(() => {
      vi.advanceTimersByTime(LAYOUT_DEADLINE_MS);
    });

    expect(result.current.gate).toMatchObject({ kind: "failed", timedOut: true });
  });
});
