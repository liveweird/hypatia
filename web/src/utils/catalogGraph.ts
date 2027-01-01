// Shaping the relationship graph for the canvas: layout request, edge looks, and the labelled
// frames that mark where a database and a schema begin and end. Pure and payload-aware only here;
// `graphLayout.ts` stays payload-free.

import type { Edge, Node } from "@xyflow/react";
import { MarkerType, Position } from "@xyflow/react";
import type { LinkKind } from "../api/assets";
import type { Graph, GraphEdge, GraphLevel, GraphNode, SuggestedGraphLine } from "../api/graph";
import {
  GRAPH_NODE_HEIGHT,
  GRAPH_NODE_WIDTH,
  isVirtualized,
  layoutOptions,
  type GraphPositions,
  type LayoutRequest,
} from "./graphLayout";

type AssetNodeData = { apiNode: GraphNode; selected: boolean; focused: boolean };
export type AssetFlowNode = Node<AssetNodeData, "asset">;

/** How each kind of link is drawn. Colour is never the only cue: dash and arrow differ too. */
export const LINK_STYLE: Record<LinkKind, { stroke: string; dash?: string; arrow: boolean }> = {
  REFERENCES: { stroke: "light-dark(var(--mantine-color-gray-7), var(--mantine-color-gray-4))", arrow: true },
  DERIVED_FROM: {
    stroke: "light-dark(var(--mantine-color-cyan-8), var(--mantine-color-cyan-4))",
    dash: "8 4",
    arrow: true,
  },
  DUPLICATES: { stroke: "light-dark(var(--mantine-color-grape-7), var(--mantine-color-grape-4))", dash: "2 4", arrow: false },
};

type BoundaryKind = "database" | "schema" | "table";
export type Boundary = { key: string; kind: BoundaryKind; label: string };

/** Innermost first: a frame has to know the size of those inside it. */
const BOUNDARY_KINDS: ReadonlyArray<BoundaryKind> = ["table", "schema", "database"];

/** What a node sits in at this level, innermost first. */
function boundariesOf(node: GraphNode, level: GraphLevel): Boundary[] {
  const boundaries: Boundary[] = [];
  if (level === "COLUMN" && node.tableId !== null) {
    boundaries.push({ key: `table:${node.tableId}`, kind: "table", label: node.tableName ?? "" });
  }
  if (level !== "SCHEMA" && node.schemaId !== null) {
    boundaries.push({ key: `schema:${node.schemaId}`, kind: "schema", label: node.schemaName ?? "" });
  }
  boundaries.push({ key: `database:${node.databaseId}`, kind: "database", label: node.databaseName });
  return boundaries;
}

const NOTHING_KEPT: ReadonlySet<number> = new Set();

/** A link as drawn: data flows from the target of a `DERIVED_FROM` to its source, so that edge is turned around. */
export function flowDirection(edge: Pick<GraphEdge, "kind" | "sourceId" | "targetId">): { source: number; target: number } {
  return edge.kind === "DERIVED_FROM"
    ? { source: edge.targetId, target: edge.sourceId }
    : { source: edge.sourceId, target: edge.targetId };
}

/**
 * What the automatic layout places: every box but those the person keeps a position for (`arrange` puts the two together).
 */
export function toLayoutRequest(graph: Graph, showAll: boolean, kept: Pick<ReadonlySet<number>, "has"> = NOTHING_KEPT): LayoutRequest {
  const placed = graph.nodes.filter((node) => !kept.has(node.id));
  // A boundary around everything groups nothing, and would only make the layout slower.
  const members = new Map<string, number>();
  const all = placed.map((node) => boundariesOf(node, graph.level).map((boundary) => boundary.key));
  for (const key of all.flat()) members.set(key, (members.get(key) ?? 0) + 1);

  const parents = new Map<string, string | undefined>();
  const nodes = placed.map((node, index) => {
    const keys = all[index].filter((key) => members.get(key) !== placed.length);
    keys.forEach((key, depth) => parents.set(key, keys[depth + 1]));
    return { id: String(node.id), cluster: keys.at(0) };
  });
  return {
    nodes,
    // An edge to a box that is not placed has no end here: dagre would invent a box for it.
    edges: graph.edges
      .filter((edge) => !kept.has(edge.sourceId) && !kept.has(edge.targetId))
      .map((edge) => {
        const { source, target } = flowDirection(edge);
        return { sourceId: String(source), targetId: String(target) };
      }),
    clusters: [...parents].map(([key, parent]) => ({ key, parent })),
    options: layoutOptions(graph.nodes.length, showAll),
  };
}

const HANDLE_SIZE = 6;

const handleAt = (type: "source" | "target", position: Position, x: number) => ({
  type,
  position,
  x: x - HANDLE_SIZE / 2,
  y: (GRAPH_NODE_HEIGHT - HANDLE_SIZE) / 2,
  width: HANDLE_SIZE,
  height: HANDLE_SIZE,
});

/**
 * What React Flow would otherwise measure in the page. Until it has, it hides a node, and it starts again for every new node
 * object, so each selection made the graph blink and now and then a measurement got lost and the nodes stayed hidden. Given as
 * `measured`, not as `width` and `height`: those would show the nodes too, but "Fit view" waits for the measured size.
 */
const MEASURES = {
  measured: { width: GRAPH_NODE_WIDTH, height: GRAPH_NODE_HEIGHT },
  handles: [handleAt("target", Position.Left, 0), handleAt("source", Position.Right, GRAPH_NODE_WIDTH)],
};

export function toFlowNodes(
  graph: Graph,
  positions: GraphPositions,
  selectedId: number | null,
  focusId: number | undefined,
): AssetFlowNode[] {
  const measures = isVirtualized(graph.nodes.length) ? {} : MEASURES;
  return graph.nodes.map((node) => ({
    id: String(node.id),
    type: "asset",
    position: positions[String(node.id)] ?? { x: 0, y: 0 },
    data: { apiNode: node, selected: node.id === selectedId, focused: node.id === focusId },
    draggable: false,
    connectable: false,
    ...measures,
  }));
}

/** An aggregated edge says how many links it stands for; a single one names its columns when it can. */
function edgeLabel(edge: GraphEdge): string | undefined {
  if (edge.count > 1) return `×${edge.count}`;
  return edge.labels[0];
}

export function toFlowEdges(graph: Graph): Edge[] {
  return graph.edges.map((edge) => {
    const { source, target } = flowDirection(edge);
    const look = LINK_STYLE[edge.kind];
    return {
      id: `${edge.kind}:${edge.sourceId}:${edge.targetId}`,
      type: "link",
      source: String(source),
      target: String(target),
      label: edgeLabel(edge),
      labelStyle: { fill: "var(--mantine-color-text)", fontSize: 11 },
      labelBgStyle: { fill: "var(--mantine-color-body)" },
      style: { stroke: look.stroke, strokeWidth: 1.5, strokeDasharray: look.dash },
      markerEnd: look.arrow ? { type: MarkerType.ArrowClosed, color: look.stroke, width: 16, height: 16 } : undefined,
      focusable: false,
    };
  });
}

export type GraphFrame = Boundary & Rect;

export type Rect = { x: number; y: number; width: number; height: number };

/** The smallest rectangle that holds them all. */
export function union(rects: ReadonlyArray<Rect>): Rect {
  const left = Math.min(...rects.map((r) => r.x));
  const top = Math.min(...rects.map((r) => r.y));
  const right = Math.max(...rects.map((r) => r.x + r.width));
  const bottom = Math.max(...rects.map((r) => r.y + r.height));
  return { x: left, y: top, width: right - left, height: bottom - top };
}

/** The room around what a frame holds, and above it for the frame's label. */
const FRAME_SIDE = 16;
const FRAME_TOP = 32;

/** The labelled frames around boxes, each with its own rectangle and what it sits in (innermost first): outermost first, so a frame paints over the one around it. */
export function framesAround(boxes: ReadonlyArray<{ rect: Rect; boundaries: ReadonlyArray<Boundary> }>): GraphFrame[] {
  const open = new Map<string, { boundary: Boundary; parent: string | undefined; inside: Rect[] }>();
  for (const { rect, boundaries } of boxes) {
    boundaries.forEach((boundary, index) => {
      if (!open.has(boundary.key)) open.set(boundary.key, { boundary, parent: boundaries[index + 1]?.key, inside: [] });
    });
    if (boundaries.length > 0) open.get(boundaries[0].key)?.inside.push(rect);
  }
  const frames: GraphFrame[] = [];
  for (const kind of BOUNDARY_KINDS) {
    const layer: GraphFrame[] = [];
    for (const { boundary, parent, inside } of open.values()) {
      if (boundary.kind !== kind) continue;
      const held = union(inside);
      const frame = {
        x: held.x - FRAME_SIDE,
        y: held.y - FRAME_TOP,
        width: held.width + 2 * FRAME_SIDE,
        height: held.height + FRAME_TOP + FRAME_SIDE,
      };
      if (parent !== undefined) open.get(parent)?.inside.push(frame);
      layer.push({ ...boundary, ...frame });
    }
    frames.unshift(...layer);
  }
  return frames;
}

/** The labelled boundaries drawn behind the nodes: the databases, their schemas and, around columns, the tables. */
export function boundaryFrames(graph: Graph, positions: GraphPositions): GraphFrame[] {
  return framesAround(
    graph.nodes.map((node) => ({
      rect: { ...(positions[String(node.id)] ?? { x: 0, y: 0 }), width: GRAPH_NODE_WIDTH, height: GRAPH_NODE_HEIGHT },
      boundaries: boundariesOf(node, graph.level),
    })),
  );
}

/** The whole picture: every node is in a frame, so the frames say it all. */
export function pictureBounds(frames: ReadonlyArray<GraphFrame>): Rect {
  return union(frames);
}

/**
 * How the lines of suggested links are drawn: nothing confirmed. Colour is never the only cue: an addition is a thicker
 * dash-dot line, a removal a wide band under the line it would take away, and each says "+" or "-" and a count.
 */
export const SUGGESTED_STYLE = {
  ADD: {
    stroke: "light-dark(var(--mantine-color-orange-8), var(--mantine-color-orange-4))",
    dash: "10 3 2 3",
    width: 2.5,
    opacity: 1,
  },
  REMOVE: {
    stroke: "light-dark(var(--mantine-color-red-7), var(--mantine-color-red-4))",
    dash: undefined,
    width: 8,
    opacity: 0.4,
  },
} as const;

/** The sign before the count of a suggested line: a plus for an addition, a minus (not a hyphen) for a removal. */
export const SUGGESTED_SIGN = { ADD: "+", REMOVE: "\u2212" } as const;

export type SuggestedEdgeData = { line: SuggestedGraphLine };

/**
 * The lines suggested links make between nodes that are on the canvas, as edges of their own. They are not part of the layout
 * request, so showing them can never move a box. A removal is drawn `under` the confirmed lines (its band marks the line it would take away), an addition `over` them.
 */
export function toSuggestedEdges(
  graph: Graph,
  lines: ReadonlyArray<SuggestedGraphLine>,
): { under: Edge<SuggestedEdgeData>[]; over: Edge<SuggestedEdgeData>[] } {
  const shown = new Set(graph.nodes.map((node) => node.id));
  const edges = lines
    .filter((line) => shown.has(line.sourceId) && shown.has(line.targetId))
    .map((line): Edge<SuggestedEdgeData> => {
      const { source, target } = flowDirection(line);
      const look = SUGGESTED_STYLE[line.action];
      const arrow = line.action === "ADD" && LINK_STYLE[line.kind].arrow;
      return {
        id: `suggested:${line.kind}:${line.action}:${line.sourceId}:${line.targetId}`,
        type: "suggested",
        source: String(source),
        target: String(target),
        label: `${SUGGESTED_SIGN[line.action]}${line.count}`,
        labelStyle: { fill: "var(--mantine-color-text)", fontSize: 11, fontWeight: 600 },
        labelBgStyle: { fill: "var(--mantine-color-body)" },
        style: { stroke: look.stroke, strokeWidth: look.width, strokeOpacity: look.opacity, strokeDasharray: look.dash, strokeLinecap: "round" },
        markerEnd: arrow ? { type: MarkerType.ArrowClosed, color: look.stroke, width: 16, height: 16 } : undefined,
        // Above the confirmed line it follows, and at least as easy to hit: where the two lie on one path the pointer is the suggestion's.
        zIndex: 1,
        interactionWidth: 24,
        data: { line },
        focusable: false,
      };
    });
  return {
    under: edges.filter((edge) => edge.data?.line.action === "REMOVE"),
    over: edges.filter((edge) => edge.data?.line.action === "ADD"),
  };
}

/** What a node is called in a list: a column with its table, the rest by name. */
export function nodeLabel(node: GraphNode): string {
  return node.kind === "COLUMN" && node.tableName ? `${node.tableName}.${node.name}` : node.name;
}
