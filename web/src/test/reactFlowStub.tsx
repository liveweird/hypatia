/* eslint-disable react-refresh/only-export-components */
// -- test scaffolding: mocked helpers/components share one file; fast-refresh is irrelevant under vitest.
import { useEffect, useRef, type ComponentType, type ReactNode } from "react";

/**
 * The `@xyflow/react` stand-in: React Flow needs real DOM measurement happy-dom cannot give, so the canvas is a
 * plain list. Each node is drawn by the page's real node component (so its face is under test), each edge is
 * a span exposing its dash, arrow and label, and clicks are forwarded. The real rendering is the e2e suite's job.
 *
 * Usage: `vi.mock("@xyflow/react", () => import("../test/reactFlowStub"));`
 */

type StubNode = {
  id: string;
  type?: string;
  position: { x: number; y: number };
  data: unknown;
};

type StubEdge = {
  id: string;
  source: string;
  target: string;
  label?: unknown;
  type?: string;
  className?: string;
  sourceHandle?: string | null;
  targetHandle?: string | null;
  style?: { strokeDasharray?: unknown; opacity?: unknown };
  markerEnd?: unknown;
  data?: unknown;
  zIndex?: number;
  interactionWidth?: number;
};

/** The sorted node ids at every `fitBounds()` call: pins that a new layout is fitted. */
export const fitBoundsCalls: string[][] = [];

/** What each of those calls was told: the rectangle to hold and how. */
export const fitBoundsViews: { bounds: { x: number; y: number; width: number; height: number }; options: unknown }[] = [];

/** The view the canvas says it has (`getViewport`); a test moves it, and puts it back. */
export const stubViewport = { x: 0, y: 0, zoom: 1 };

/** Every view set by hand (`setViewport`): a canvas that holds a box in its place sets one and fits nothing. */
export const setViewportCalls: { x: number; y: number; zoom: number }[] = [];

export const MarkerType = { ArrowClosed: "arrowclosed" };
export const Position = { Left: "left", Right: "right" };

export function Handle() {
  return null;
}
export function BaseEdge() {
  return null;
}
export function getBezierPath(): [string, number, number] {
  return ["", 0, 0];
}
export function Background() {
  return null;
}
export function Controls() {
  return null;
}
export function ViewportPortal({ children }: { children: ReactNode }) {
  return <div data-testid="viewport-portal">{children}</div>;
}

export function ReactFlow({
  nodes,
  edges,
  nodeTypes,
  onInit,
  onNodeClick,
  onPaneClick,
  onEdgeClick,
  onlyRenderVisibleElements,
  "data-drawn-nodes": drawnNodes,
  children,
}: {
  nodes: StubNode[];
  edges: StubEdge[];
  nodeTypes: Record<string, ComponentType<{ data: unknown }>>;
  onInit?: (instance: {
    fitBounds: (bounds: { x: number; y: number; width: number; height: number }, options?: unknown) => void;
    getViewport: () => { x: number; y: number; zoom: number };
    setViewport: (viewport: { x: number; y: number; zoom: number }) => void;
  }) => void;
  onNodeClick?: (event: unknown, node: StubNode) => void;
  onPaneClick?: () => void;
  onEdgeClick?: (event: unknown, edge: StubEdge) => void;
  onlyRenderVisibleElements?: boolean;
  "data-drawn-nodes"?: number;
  children?: ReactNode;
}) {
  const nodesRef = useRef(nodes);
  useEffect(() => {
    nodesRef.current = nodes;
  });
  useEffect(() => {
    onInit?.({
      fitBounds: (bounds, options) => {
        fitBoundsCalls.push(nodesRef.current.map((n) => n.id).sort());
        fitBoundsViews.push({ bounds, options });
      },
      getViewport: () => ({ ...stubViewport }),
      setViewport: (viewport) => void setViewportCalls.push(viewport),
    });
    // eslint-disable-next-line react-hooks/exhaustive-deps -- React Flow calls onInit once, when the instance exists
  }, []);

  return (
    <div data-testid="flow" data-virtualized={String(onlyRenderVisibleElements ?? false)} data-drawn-nodes={drawnNodes}>
      <button type="button" data-testid="pane" onClick={onPaneClick}>
        pane
      </button>
      {children}
      {edges.map((edge) => (
        <span
          key={edge.id}
          // A suggested line is told apart by its id (kind, action and ends); a confirmed one by its ends.
          data-testid={edge.type === "suggested" ? edge.id : `edge:${edge.source}>${edge.target}`}
          data-edge-id={edge.id}
          data-source-handle={edge.sourceHandle ?? ""}
          data-target-handle={edge.targetHandle ?? ""}
          data-class={edge.className ?? ""}
          data-opacity={String(edge.style?.opacity ?? "")}
          data-dash={String(edge.style?.strokeDasharray ?? "")}
          data-arrow={String(edge.markerEnd !== undefined)}
          data-z={String(edge.zIndex ?? 0)}
          data-hit={String(edge.interactionWidth ?? 20)}
          onClick={(event) => onEdgeClick?.(event, edge)}
        >
          {String(edge.label ?? "")}
        </span>
      ))}
      {nodes.map((node) => {
        const Node = nodeTypes[node.type ?? ""];
        return (
          <div key={node.id} data-testid={`node:${node.id}`} data-x={node.position.x} data-y={node.position.y} onClick={(event) => onNodeClick?.(event, node)}>
            <Node data={node.data} />
          </div>
        );
      })}
    </div>
  );
}
