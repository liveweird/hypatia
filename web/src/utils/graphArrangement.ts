// The arrangement a person made of the graph, laid over the automatic layout. Pure: no React, no request.
//
// A position is kept in the picture of its own database at one level. The canvas shows that picture moved by the database's
// `offset`: where a box is drawn is where it is kept plus the offset. With nothing kept on screen the canvas is the automatic
// layout untouched.

import type { Graph, GraphLevel, GraphNode } from "../api/graph";
import type { KeptGraphPosition } from "../api/graphPositions";
import { union, type Rect } from "./catalogGraph";
import { GRAPH_NODE_HEIGHT, GRAPH_NODE_WIDTH, type GraphPositions } from "./graphLayout";
import { GRAPH_COORDINATE_MAX } from "./limits";

/** The room between the arranged boxes and those placed beside them, and between one database's block and the next. */
const GAP = 120;

export type Point = { x: number; y: number };
export type Offsets = ReadonlyMap<number, Point>;

const ORIGIN: Point = { x: 0, y: 0 };

/**
 * Whether the boxes of this picture can be arranged, and what is kept of them drawn. The one place that says a picture around
 * one asset stays automatic.
 */
export function isArrangeable(focusId: number | undefined): boolean {
  return focusId === undefined;
}

/** The level whose positions a picture reads; none for one that is not arranged. */
export function arrangementLevel(focusId: number | undefined, level: GraphLevel | undefined): GraphLevel | null {
  return isArrangeable(focusId) && level ? level : null;
}

/** Databases drawn as one piece: one arranged database, or all the others as the automatic layout drew them. */
type Block = { nodes: GraphNode[]; frames: Map<number, Point> };
/** One database of the graph: its boxes, and the rectangles of everything placed for it, hidden boxes included. */
type Database = { id: number; nodes: GraphNode[]; taken: Rect[] };

function grouped<T>(items: Iterable<T>, keyOf: (item: T) => number): Map<number, T[]> {
  const groups = new Map<number, T[]>();
  for (const item of items) {
    const group = groups.get(keyOf(item));
    if (group) group.push(item);
    else groups.set(keyOf(item), [item]);
  }
  return groups;
}

const boxAt = ({ x, y }: Point): Rect => ({ x, y, width: GRAPH_NODE_WIDTH, height: GRAPH_NODE_HEIGHT });

function translate(positions: GraphPositions, nodes: ReadonlyArray<GraphNode>, move: Point): void {
  for (const node of nodes) {
    const at = positions[String(node.id)];
    positions[String(node.id)] = { x: at.x + move.x, y: at.y + move.y };
  }
}

const rectsOf = (positions: GraphPositions, nodes: ReadonlyArray<GraphNode>): Rect[] => nodes.map((node) => boxAt(positions[String(node.id)]));

/** How far boxes without a place move, as one piece, to stand right of `taken`, their top at `top`. */
function beside(taken: Rect, group: Rect, top: number): Point {
  return { x: taken.x + taken.width + GAP - group.x, y: top - group.y };
}

/**
 * The databases whose offset is the one already on screen: each stays exactly there, and its boxes without a place go right of
 * everything on the canvas, so that they cover nothing. Returns the rectangle around all of it.
 */
function placeHeld(databases: ReadonlyArray<Database & { offset: Point }>, positions: GraphPositions, placed: (node: GraphNode) => boolean): Rect | null {
  if (databases.length === 0) return null;
  const moved = (rect: Rect, by: Point): Rect => ({ ...rect, x: rect.x + by.x, y: rect.y + by.y });
  let all = union(databases.flatMap(({ taken, offset }) => taken.map((rect) => moved(rect, offset))));
  for (const { nodes, taken, offset } of databases) {
    translate(positions, nodes.filter(placed), offset);
    const unplaced = nodes.filter((node) => !placed(node));
    if (unplaced.length === 0) continue;
    const group = union(rectsOf(positions, unplaced));
    const move = beside(all, group, union(taken).y + offset.y);
    translate(positions, unplaced, move);
    all = union([all, moved(group, move)]);
  }
  return all;
}

/** Puts each block under what is before it, left edges aligned; without anything before it the first stays. */
function stack(blocks: ReadonlyArray<Block>, positions: GraphPositions, before: Rect | null, offsets: Map<number, Point>): void {
  let first = before;
  let bottom = before ? before.y + before.height : 0;
  for (const block of blocks) {
    const box = union(rectsOf(positions, block.nodes));
    const move: Point = first ? { x: first.x - box.x, y: bottom + GAP - box.y } : ORIGIN;
    first ??= box;
    bottom = box.y + box.height + move.y;
    translate(positions, block.nodes, move);
    for (const [databaseId, frame] of block.frames) offsets.set(databaseId, { x: frame.x + move.x, y: frame.y + move.y });
  }
}

/**
 * Where every box of the graph is drawn. `dagrePositions` is the automatic layout of the boxes that have no kept position
 * (`toLayoutRequest` with the same `kept`); `kept` is everything the person keeps at the graph's level, boxes that are not
 * shown included.
 *
 * - A kept box is where it was kept. The others of its database move as one piece to the right of everything kept for that
 *   database, so a box that is hidden now is not covered when it comes back.
 * - Databases with a kept box on screen are blocks of their own, by name and then id; all others are one block as the
 *   automatic layout drew them, last. The blocks are stacked, because where databases are to one another is not kept.
 * - A database whose kept boxes are all hidden is drawn as the automatic layout did, and its offset says that those boxes
 *   stand left of the shown ones, so that a drop does not keep a box on a hidden one.
 * - `held` are the offsets of the picture already on screen (with `pinned` as `kept`): those databases are not stacked again,
 *   so that a newer graph of the same picture moves nothing. A database that is new to it goes under all of them.
 */
export function arrange(
  graph: Graph,
  dagrePositions: GraphPositions,
  kept: ReadonlyMap<number, KeptGraphPosition>,
  held: Offsets | null = null,
): { positions: GraphPositions; offsets: Offsets } {
  const positions: GraphPositions = {};
  for (const node of graph.nodes) {
    const at = kept.get(node.id) ?? dagrePositions[String(node.id)] ?? ORIGIN;
    positions[String(node.id)] = { x: at.x, y: at.y };
  }
  const placed = (node: GraphNode) => kept.has(node.id);
  const keptByDatabase = grouped(kept.values(), (place) => place.databaseId);

  const offsets = new Map<number, Point>();
  const onScreen: (Database & { offset: Point })[] = [];
  const arranged: { name: string; id: number; block: Block }[] = [];
  const rest: Block = { nodes: [], frames: new Map() };
  for (const [databaseId, nodes] of grouped(graph.nodes, (node) => node.databaseId)) {
    const taken = (keptByDatabase.get(databaseId) ?? []).map(boxAt);
    const offset = taken.length > 0 ? held?.get(databaseId) : undefined;
    if (offset) {
      onScreen.push({ id: databaseId, nodes, taken, offset });
      offsets.set(databaseId, offset);
      continue;
    }
    const unplaced = nodes.filter((node) => !placed(node));
    let shift = ORIGIN;
    if (taken.length > 0 && unplaced.length > 0) {
      const everything = union(taken);
      shift = beside(everything, union(rectsOf(positions, unplaced)), everything.y);
    }
    if (unplaced.length === nodes.length) {
      rest.nodes.push(...nodes);
      // Not `-shift.x`: that makes a -0 of nothing.
      rest.frames.set(databaseId, { x: 0 - shift.x, y: 0 - shift.y });
      continue;
    }
    translate(positions, unplaced, shift);
    arranged.push({ name: nodes[0].databaseName, id: databaseId, block: { nodes, frames: new Map([[databaseId, ORIGIN]]) } });
  }
  arranged.sort((a, b) => a.name.localeCompare(b.name) || a.id - b.id);

  const blocks = arranged.map((database) => database.block);
  if (rest.nodes.length > 0) blocks.push(rest);
  stack(blocks, positions, placeHeld(onScreen, positions, placed), offsets);
  return { positions, offsets };
}

/** A box as it is on the canvas now. */
type LiveNode = { id: string; position: Point };

/**
 * What is on screen, as places: every box where it is drawn now, in the frame of its database, added to what is kept. Handed to
 * `toLayoutRequest` and `arrange` (with the same `offsets`), it makes a newer graph of the same picture move none of them.
 */
export function pinned(
  kept: ReadonlyMap<number, KeptGraphPosition>,
  liveNodes: ReadonlyArray<LiveNode>,
  graph: Graph,
  offsets: Offsets,
): ReadonlyMap<number, KeptGraphPosition> {
  const places = new Map(kept);
  const nodes = new Map(graph.nodes.map((node) => [String(node.id), node]));
  for (const live of liveNodes) {
    const node = nodes.get(live.id);
    if (!node) continue;
    const offset = offsets.get(node.databaseId) ?? ORIGIN;
    const { id: assetId, databaseId } = node;
    places.set(assetId, { assetId, databaseId, x: live.position.x - offset.x, y: live.position.y - offset.y });
  }
  return places;
}

/**
 * What "back to automatic" would forget: everything kept for the databases of the graph, and how much of it is of boxes the
 * graph does not show.
 */
export function arrangedOnScreen(
  graph: Graph,
  kept: ReadonlyMap<number, KeptGraphPosition>,
): { databaseIds: number[]; boxes: number; hidden: number } {
  const shown = new Set(graph.nodes.map((node) => node.id));
  const databases = new Set(graph.nodes.map((node) => node.databaseId));
  const places = [...kept.values()].filter((place) => databases.has(place.databaseId));
  return {
    databaseIds: [...new Set(places.map((place) => place.databaseId))].sort((a, b) => a - b),
    boxes: places.length,
    hidden: places.filter((place) => !shown.has(place.assetId)).length,
  };
}

/** A coordinate as it is kept: a whole number of pixels within what the server takes (`+ 0` turns -0 into 0). */
function keptCoordinate(value: number): number {
  return Math.min(GRAPH_COORDINATE_MAX, Math.max(-GRAPH_COORDINATE_MAX, Math.round(value))) + 0;
}

/**
 * What a drop keeps: the moved boxes, and every other box on screen of their databases that has no kept position yet, so that
 * a reload does not redraw those around the one that was moved. `liveNodes` are the canvas's boxes where they are now,
 * `offsets` those of the `arrange` that drew them.
 */
export function toKeep(
  movedIds: ReadonlyArray<string>,
  liveNodes: ReadonlyArray<LiveNode>,
  graph: Graph,
  kept: Pick<ReadonlySet<number>, "has">,
  offsets: Offsets,
): KeptGraphPosition[] {
  const moved = new Set(movedIds);
  const nodes = new Map(graph.nodes.map((node) => [String(node.id), node]));
  const databases = new Set(movedIds.map((id) => nodes.get(id)?.databaseId));
  return liveNodes.flatMap((live) => {
    const node = nodes.get(live.id);
    if (!node || !(moved.has(live.id) || (databases.has(node.databaseId) && !kept.has(node.id)))) return [];
    const offset = offsets.get(node.databaseId) ?? ORIGIN;
    return [
      {
        assetId: node.id,
        databaseId: node.databaseId,
        x: keptCoordinate(live.position.x - offset.x),
        y: keptCoordinate(live.position.y - offset.y),
      },
    ];
  });
}
