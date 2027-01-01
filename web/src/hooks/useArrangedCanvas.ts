// What the graph canvas draws: the automatic layout, with what the person arranged laid over it, and the boxes as they are
// being moved. The rules of the arrangement are `utils/graphArrangement.ts`; here is when they are applied.

import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useMediaQuery } from "@mantine/hooks";
import { NodeChangeset } from "@xyflow/react";
import type { Graph } from "../api/graph";
import type { KeptGraphPosition } from "../api/graphPositions";
import { boundaryFrames, pictureBounds, toFlowNodes, toLayoutRequest, type AssetFlowNode, type Rect } from "../utils/catalogGraph";
import { arrange, pinned, toKeep, type Offsets, type Point } from "../utils/graphArrangement";
import type { GraphPositions } from "../utils/graphLayout";
import type { LayoutResult } from "./useGraphLayoutWorker";
import { useGatedLayout } from "./useGatedLayout";
import type { useGraphPositions } from "./useGraphPositions";

/** How long the first picture waits for the positions before it is drawn automatically. */
const POSITIONS_WAIT_MS = 500;

const NOTHING_KEPT: ReadonlyMap<number, KeptGraphPosition> = new Map();
const NO_NODES: AssetFlowNode[] = [];

/** What one layout is made from: taken when a graph arrives and when the positions are read or reset, never at a drop. */
type Input = {
  graph: Graph;
  picture: string;
  /** Whether the positions had been read. */
  ready: boolean;
  resets: number;
  /** Counts the drops made while a layout was waiting, which has to be made again with them. */
  redo: number;
  /** The boxes that have a place: what is kept, and for a picture that is held what is on screen. */
  places: ReadonlyMap<number, KeptGraphPosition>;
  held: Offsets | null;
};
type Job = { request: ReturnType<typeof toLayoutRequest>; graph: Graph | null; key: string };
type Laid = { input: Input; drawn: LayoutResult<Job>; positions: GraphPositions; offsets: Offsets; bounds: Rect };
/** The canvas: the layout it shows, its boxes where they are now, and where each was before the move under way. */
type Screen = { laid: Laid; nodes: AssetFlowNode[]; settled: GraphPositions };
/** What the page says of the boxes, beside where they are. */
type Look = { selectedId: number | null; focusId: number | undefined; movable: boolean; draggable: boolean };

const samePlace = (a: Point | undefined, b: Point) => a !== undefined && Math.round(a.x) === Math.round(b.x) && Math.round(a.y) === Math.round(b.y);

const samePositions = (a: GraphPositions, b: GraphPositions) =>
  Object.keys(a).length === Object.keys(b).length && Object.entries(b).every(([id, at]) => a[id]?.x === at.x && a[id]?.y === at.y);

/**
 * The input of a new layout. A picture on screen that is arranged is held: the boxes on it stay where they are, whatever the
 * newer graph or a reload would do. One with nothing kept on it is laid out afresh, as ever.
 */
function inputFrom(next: Omit<Input, "places" | "held">, kept: ReadonlyMap<number, KeptGraphPosition>, screen: Screen | null): Input {
  const was = screen?.laid.input;
  const hold =
    screen !== null &&
    was !== undefined &&
    was.ready &&
    next.ready &&
    was.picture === next.picture &&
    was.resets === next.resets &&
    screen.nodes.some((node) => kept.has(Number(node.id)));
  if (!hold) return { ...next, places: kept, held: null };
  return { ...next, places: pinned(kept, screen.nodes, was.graph, screen.laid.offsets), held: screen.laid.offsets };
}

/**
 * The arrangement laid over an automatic layout. The view is fitted again (a new `bounds`) only for a picture that is not held
 * and that differs from what is on screen.
 */
function layOut(input: Input, drawn: LayoutResult<Job>, screen: Screen | null): Laid {
  const { positions, offsets } = arrange(input.graph, drawn.positions, input.places, input.held);
  const same = screen !== null && screen.laid.input.graph === input.graph && samePositions(screen.settled, positions);
  const shown = same ? screen.settled : positions;
  const bounds = screen !== null && (same || input.held) ? screen.laid.bounds : pictureBounds(boundaryFrames(input.graph, shown));
  return { input, drawn, positions: shown, offsets, bounds };
}

/** Whether `waiting` has lasted too long to wait any further. */
function useGivenUp(waiting: boolean): boolean {
  const [givenUp, setGivenUp] = useState(false);
  if (!waiting && givenUp) setGivenUp(false);
  useEffect(() => {
    if (!waiting) return;
    const timer = window.setTimeout(() => setGivenUp(true), POSITIONS_WAIT_MS);
    return () => window.clearTimeout(timer);
  }, [waiting]);
  return waiting && givenUp;
}

type Arrangement = ReturnType<typeof useGraphPositions>;

/**
 * The layout of `graph` with what is arranged of it: the input, what the worker drew from it, and the two put together.
 * `screen` is what the canvas shows, `frozen` that a box is held by the pointer.
 */
function useArrangedLayout({
  graph,
  picture,
  stale,
  arrangeable,
  arrangement,
  screen,
  frozen,
}: {
  graph: Graph;
  picture: string;
  stale: boolean;
  arrangeable: boolean;
  arrangement: Arrangement;
  screen: Screen | null;
  frozen: boolean;
}) {
  const ready = arrangeable && arrangement.phase === "ready";
  const waiting = arrangeable && arrangement.phase === "loading";
  const givenUp = useGivenUp(waiting);
  const resets = arrangeable ? arrangement.resets : 0;
  const [input, setInput] = useState<Input | null>(null);
  const [laid, setLaid] = useState<Laid | null>(null);
  const [redo, setRedo] = useState(0);

  // Nothing new while a box is held: replacing the boxes then blanks the canvas, and would move the box back.
  const changed = input === null || input.graph !== graph || input.ready !== ready || input.resets !== resets || input.redo !== redo;
  if (changed && !stale && !frozen && (!waiting || givenUp)) {
    setInput(inputFrom({ graph, picture, ready, resets, redo }, ready ? arrangement.positions : NOTHING_KEPT, screen));
  }

  // The layout is made again only when other boxes are left out of it: positions that say nothing of this graph change nothing.
  const inputGraph = input?.graph ?? null;
  const key = useMemo(
    () => (input ? input.graph.nodes.filter((node) => input.places.has(node.id)).map((node) => node.id).join(",") : ""),
    [input],
  );
  const build = useCallback(
    (showAll: boolean): Job => {
      const placed = new Set(key.split(",").map(Number));
      const request = inputGraph ? toLayoutRequest(inputGraph, showAll, placed) : { nodes: [], edges: [] };
      return { request, graph: inputGraph, key };
    },
    [inputGraph, key],
  );
  const { drawn, gate } = useGatedLayout(inputGraph ?? graph, inputGraph?.nodes.length ?? 0, build);

  const fits = input !== null && drawn !== null && drawn.source.graph === input.graph && drawn.source.key === key;
  if (fits && (laid?.input !== input || laid.drawn !== drawn)) setLaid(layOut(input, drawn, screen));

  // A newer layout of the picture on screen is waited for on the canvas, or the view would be lost.
  const onCanvas = screen !== null && (gate === null || (gate.kind === "computing" && screen.laid.input.picture === input?.picture));
  return {
    // Only what was made from the input as it is now: a layout from before a drop would put the box back.
    laid: laid !== null && laid.input === input && input.redo === redo ? laid : null,
    ready,
    resets,
    /** The positions of another picture are waited for, and the one before is still up. */
    awaiting: waiting && !givenUp && !stale && screen !== null && screen.laid.input.picture !== picture,
    /** What stands in place of the canvas, and nothing while there is one to show. */
    gate: onCanvas ? null : (gate ?? ({ kind: "computing" } as const)),
    /** A drop: a layout from before it that is still on its way is made again, from the screen as it is now. */
    dropped: () => {
      if (screen !== null && (laid !== screen.laid || input !== screen.laid.input)) setRedo((count) => count + 1);
    },
  };
}

/** A box as the page has it now: selected, focused, and whether it can be moved. The same object when nothing differs. */
function dressed(node: AssetFlowNode, look: Look): AssetFlowNode {
  const id = Number(node.id);
  const selected = id === look.selectedId;
  const focused = id === look.focusId;
  // React Flow's own `selected` is what the arrow keys move.
  const held = look.movable && selected;
  const same = node.data.selected === selected && node.data.focused === focused;
  if (same && node.draggable === look.draggable && Boolean(node.selected) === held) return node;
  return { ...node, data: { ...node.data, selected, focused }, draggable: look.draggable, selected: held };
}

/** A box back where it last came to rest; the same object when it is there. */
function settled(node: AssetFlowNode, at: Point): AssetFlowNode {
  if (!node.dragging && node.position.x === at.x && node.position.y === at.y) return node;
  return { ...node, position: at, dragging: false };
}

/** The canvas of `graph`: its boxes as arranged and as they are being moved. */
export function useArrangedCanvas({
  graph,
  picture,
  stale,
  arrangeable,
  arrangement,
  selectedId,
  focusId,
  onSelect,
  onArranged,
}: {
  graph: Graph;
  /** What was asked for: another one (filters, level, focus) is another picture, laid out afresh. */
  picture: string;
  /** The graph is the one being replaced: nothing is laid out from it and nothing moved on it. */
  stale: boolean;
  /** Whether the boxes of this picture can be arranged at all (`isArrangeable`). */
  arrangeable: boolean;
  arrangement: Arrangement;
  selectedId: number | null;
  focusId: number | undefined;
  onSelect: (id: number) => void;
  /** The server has the first positions of a database that had nothing kept. */
  onArranged: () => void;
}) {
  const [screen, setScreen] = useState<(Screen & { look: string }) | null>(null);
  const [dragging, setDragging] = useState(false);
  // While the pointer holds a box: what it has come to rest with, which `release` judges.
  const held = useRef<Map<string, Point> | null>(null);
  // The click that ends a drag opens nothing.
  const dragged = useRef(false);
  // React Flow called a drag off. It says so once for each finger on the box, and what it says after the first is no move.
  const calledOff = useRef(false);
  const { laid, ready, resets, awaiting, gate, dropped } = useArrangedLayout({
    graph,
    picture,
    stale,
    arrangeable,
    arrangement,
    screen,
    frozen: dragging,
  });

  const shown = screen?.laid.input;
  // A drop must never overwrite an arrangement the screen has not seen, nor be made on a picture that is on its way out.
  const movable = ready && !stale && shown !== undefined && shown.ready && shown.resets === resets && shown.picture === picture;
  // A finger on a box pans, as it always did: a stray touch would keep a whole database.
  const coarse = useMediaQuery("(pointer: coarse)", false, { getInitialValueInEffect: false });
  const look: Look = { selectedId, focusId, movable, draggable: movable && !coarse };
  const lookKey = JSON.stringify(look);

  if (laid !== null && screen?.laid !== laid && !dragging) {
    const kept = screen !== null && screen.settled === laid.positions && screen.laid.input.graph === laid.input.graph;
    const nodes = kept ? screen.nodes : toFlowNodes(laid.input.graph, laid.positions, null, undefined);
    setScreen({ laid, nodes: nodes.map((node) => dressed(node, look)), settled: laid.positions, look: lookKey });
  } else if (screen !== null && screen.look !== lookKey) {
    setScreen({ ...screen, nodes: screen.nodes.map((node) => dressed(node, look)), look: lookKey });
  }

  const frames = useMemo(
    () => (screen ? boundaryFrames(screen.laid.input.graph, Object.fromEntries(screen.nodes.map((node) => [node.id, node.position]))) : []),
    [screen],
  );

  /** Keeps what came to rest somewhere else than it was: one that ends where it began is no move. */
  const drop = (rested: ReadonlyMap<string, Point>) => {
    if (!screen || !movable) return;
    const moved = [...rested].filter(([id, to]) => !samePlace(screen.settled[id], to));
    if (moved.length === 0) return;
    setScreen((now) => now && { ...now, settled: { ...now.settled, ...Object.fromEntries(moved) } });
    const liveNodes = screen.nodes.map((node) => ({ id: node.id, position: rested.get(node.id) ?? node.position }));
    const ids = moved.map(([id]) => id);
    const entries = toKeep(ids, liveNodes, screen.laid.input.graph, arrangement.positions, screen.laid.offsets);
    const arranged = new Set([...arrangement.positions.values()].map((place) => place.databaseId));
    const first = entries.some((entry) => !arranged.has(entry.databaseId));
    arrangement.keep(entries, first ? onArranged : undefined);
    dropped();
  };

  const select = (id: number) => {
    if (!dragged.current) onSelect(id);
  };

  /** A drag that was called off: nothing of it counts, and the box goes back. */
  const cancel = () => {
    if (!held.current) return;
    held.current = null;
    dragged.current = false;
    setDragging(false);
    setScreen((now) => now && { ...now, nodes: now.nodes.map((node) => settled(node, now.settled[node.id])) });
  };

  /** A new press or key: a drag that React Flow let go of without a word is over, and what comes now is the person's. */
  const interrupt = () => {
    cancel();
    calledOff.current = false;
  };

  const onNodesChange = (changes: NodeChangeset<AssetFlowNode>) => {
    // Enter or space on React Flow's own tab stop asks for a selection, which is the page's to hold. A drag asks for none
    // (`selectNodesOnDrag` is off).
    for (const change of changes) if (change.type === "select" && change.selected) select(Number(change.id));
    // Where a box is and how big React Flow found it. Which one is selected is the page's to say, and none is removed.
    const applied = [...changes].filter(
      (change) => change.type === "dimensions" || (change.type === "position" && !(calledOff.current && change.dragging === false)),
    );
    if (applied.length === 0) return;
    setScreen((now) => now && { ...now, nodes: new NodeChangeset<AssetFlowNode>(applied).applyTo(now.nodes) });
    const places = applied.filter((change) => change.type === "position");
    if (places.length === 0) return;
    setDragging(places.some((change) => change.dragging === true));
    const rested = places.flatMap((change) => (change.dragging === false && change.position ? [[change.id, change.position] as const] : []));
    const pointer = held.current;
    // An arrow key moves a box to rest at once; the end of a pointer drag waits for `release`.
    if (!pointer) {
      if (rested.length > 0) drop(new Map(rested));
      return;
    }
    for (const [id, to] of rested) pointer.set(id, to);
    // React Flow reports a drag that was called off (a second finger) as one that came to rest, and never says that it stopped.
    // A drag that ends says both at once, so what is still held a moment later was called off.
    if (rested.length > 0)
      queueMicrotask(() => {
        if (held.current !== pointer) return;
        cancel();
        calledOff.current = true;
      });
  };

  const hold = () => {
    calledOff.current = false;
    dragged.current = true;
    held.current = new Map();
  };

  /**
   * The pointer let go. `putBack`: where it took hold. React Flow starts a drag only some pixels on, so the box is then those
   * pixels away from where it was; it goes back, and that was no move.
   */
  const release = (putBack: boolean) => {
    const rested = held.current;
    held.current = null;
    setDragging(false);
    // After the click that ends the drag.
    window.setTimeout(() => {
      dragged.current = false;
    }, 0);
    if (!rested || rested.size === 0) return;
    if (!putBack) drop(rested);
    else
      setScreen(
        (now) => now && { ...now, nodes: now.nodes.map((node) => (rested.has(node.id) ? { ...node, position: now.settled[node.id] } : node)) },
      );
  };

  /** What the buttons of a box's panel do: the same as a drop. Answers where the box went. */
  const moveBy = (id: number, dx: number, dy: number): Point | null => {
    const box = screen?.nodes.find((node) => node.id === String(id));
    if (!box || !movable) return null;
    const to = { x: box.position.x + dx, y: box.position.y + dy };
    setScreen((now) => now && { ...now, nodes: now.nodes.map((node) => (node.id === box.id ? { ...node, position: to } : node)) });
    drop(new Map([[box.id, to]]));
    return to;
  };

  return {
    /** The graph on the canvas, which may be the one before the newest while that is laid out. */
    drawnGraph: screen?.laid.input.graph ?? null,
    nodes: screen?.nodes ?? NO_NODES,
    frames,
    /** A new one asks for the view to be fitted to it. */
    bounds: screen?.laid.bounds ?? null,
    gate,
    movable,
    draggable: look.draggable,
    /** The picture on the canvas is on its way out, as one being replaced is. */
    awaiting,
    onNodesChange,
    select,
    hold,
    release,
    interrupt,
    moveBy,
  };
}
