import { useMemo, useState } from "react";
import { LARGE_GRAPH_NODES, type LayoutRequest } from "../utils/graphLayout";
import { useGraphLayoutWorker, type LayoutResult } from "./useGraphLayoutWorker";

/** What stands in place of the canvas. A canvas hands it to `GraphLayoutGate`, with the counts and words of its own. */
export type LayoutGate =
  | { kind: "large"; onShowAll: () => void }
  | { kind: "tooLarge" }
  | { kind: "failed"; timedOut: boolean; onRetry: () => void }
  | { kind: "computing" };

/** No gate is something to draw. */
type GatedLayout<S> = { drawn: LayoutResult<S>; gate: null } | { drawn: LayoutResult<S> | null; gate: LayoutGate };

/**
 * The layout of a canvas behind the large-graph gate: it asks before laying out more than `LARGE_GRAPH_NODES` boxes, lays out off the
 * main thread, and says which gate stands in place of the canvas (none once there is something to draw, and while a newer layout is
 * pending the previous one stays in `drawn`). [subject]: what "show everything" was said about, so a different one asks again.
 * [count]: the boxes it would draw. [build] must be stable (`useCallback`): a new one is a new layout.
 */
export function useGatedLayout<S extends { request: LayoutRequest }>(
  subject: object,
  count: number,
  build: (showAll: boolean) => S,
): GatedLayout<S> {
  const [shownAllFor, setShownAllFor] = useState<object | null>(null);
  const showAll = shownAllFor === subject;
  const tooLargeToAsk = count > LARGE_GRAPH_NODES;
  const gated = tooLargeToAsk && !showAll;
  const job = useMemo(() => (gated ? null : build(showAll)), [build, gated, showAll]);
  const layout = useGraphLayoutWorker(job);
  const drawn = layout.result;

  if (gated) return { drawn, gate: { kind: "large", onShowAll: () => setShownAllFor(subject) } };
  if (layout.status === "timeout" || layout.status === "error") {
    const failed: LayoutGate = { kind: "failed", timedOut: layout.status === "timeout", onRetry: layout.retry };
    return { drawn, gate: showAll && tooLargeToAsk ? { kind: "tooLarge" } : failed };
  }
  return drawn ? { drawn, gate: null } : { drawn, gate: { kind: "computing" } };
}
