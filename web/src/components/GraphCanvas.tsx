import { useEffect, useMemo, useRef, useState } from "react";
import { Box, Paper, VisuallyHidden, useComputedColorScheme } from "@mantine/core";
import { Background, Controls, ReactFlow, type ReactFlowInstance } from "@xyflow/react";
import "@xyflow/react/dist/style.css";
import { useTranslation } from "react-i18next";
import type { Graph, GraphNode, SuggestedGraphLine } from "../api/graph";
import { useArrangedCanvas } from "../hooks/useArrangedCanvas";
import type { useGraphPositions } from "../hooks/useGraphPositions";
import { toFlowEdges, toSuggestedEdges, type AssetFlowNode, type SuggestedEdgeData } from "../utils/catalogGraph";
import { GRAPH_MIN_ZOOM, isVirtualized } from "../utils/graphLayout";
import { showSuccessToast } from "../utils/toast";
import CatalogGraphNode from "./CatalogGraphNode";
import GraphArrangementNote from "./GraphArrangementNote";
import GraphFrames from "./GraphFrames";
import GraphLayoutGate from "./GraphLayoutGate";
import GraphLinkEdge from "./GraphLinkEdge";
import GraphSuggestedEdge from "./GraphSuggestedEdge";
import GraphNodePanel from "./GraphNodePanel";

const NODE_TYPES = { asset: CatalogGraphNode };
const EDGE_TYPES = { link: GraphLinkEdge, suggested: GraphSuggestedEdge };
const NO_LINES: ReadonlyArray<SuggestedGraphLine> = [];
/** How far the pointer goes with a box held before it is a drag and not a click, in screen pixels. */
const DRAG_THRESHOLD = 4;
const MOVED = {
  left: "graph.arrange.movedLeft",
  right: "graph.arrange.movedRight",
  up: "graph.arrange.movedUp",
  down: "graph.arrange.movedDown",
} as const;
type Direction = keyof typeof MOVED;
/** Keys that only change what another key or the pointer does. */
const MODIFIER_KEYS = new Set(["Shift", "Control", "Alt", "Meta"]);

function directionOf(dx: number, dy: number): Direction {
  if (dx !== 0) return dx < 0 ? "left" : "right";
  return dy < 0 ? "up" : "down";
}

/**
 * Lays a graph out off the main thread and draws it: the large-graph gate, the computing and failed states, then
 * the canvas with its boundary frames and the panel of the selected node. A graph is never empty here (the page
 * answers that itself). The boxes can be arranged where `useArrangedCanvas` says so.
 */
export default function GraphCanvas({
  graph,
  picture,
  stale,
  arrangeable,
  arrangement,
  focusId,
  selectedId,
  onSelect,
  onFocus,
  canShowTopLevel,
  onShowTopLevel,
  suggestedLines = NO_LINES,
  onOpenSuggested,
}: {
  graph: Graph;
  /** What was asked for, and whether `graph` still answers the request before (`useArrangedCanvas`). */
  picture: string;
  stale: boolean;
  arrangeable: boolean;
  arrangement: ReturnType<typeof useGraphPositions>;
  focusId: number | undefined;
  selectedId: number | null;
  onSelect: (id: number | null) => void;
  onFocus: (node: GraphNode) => void;
  /** Whether a coarser level exists to fall back to; the gates offer it when there is one. */
  canShowTopLevel: boolean;
  onShowTopLevel: () => void;
  /** The lines the waiting link suggestions make between the nodes: drawn over the graph, never part of its layout. */
  suggestedLines?: ReadonlyArray<SuggestedGraphLine>;
  /** A click on a suggested line: the person goes to the suggestions behind it. Nothing is decided on the graph. */
  onOpenSuggested?: (line: SuggestedGraphLine) => void;
}) {
  const { t } = useTranslation();
  const colorScheme = useComputedColorScheme("light");
  // Where the pointer took hold.
  const pressed = useRef({ x: 0, y: 0 });
  // What a "Move" button did, said as React Flow says what an arrow key did.
  const [announcement, setAnnouncement] = useState("");
  const canvas = useArrangedCanvas({
    graph,
    picture,
    stale,
    arrangeable,
    arrangement,
    selectedId,
    focusId,
    onSelect,
    onArranged: () =>
      showSuccessToast(t(graph.level === "SCHEMA" ? "graph.arrange.toastSchemas" : "graph.arrange.toastTables")),
  });
  const { drawnGraph, nodes, frames, bounds, gate, movable, draggable, awaiting, onNodesChange } = canvas;
  const [flow, setFlow] = useState<ReactFlowInstance<AssetFlowNode> | null>(null);

  // The confirmed edges alone are what the layout was made from: the suggested ones are added after it, so they cannot move a box.
  const edges = useMemo(() => {
    if (!drawnGraph) return [];
    const suggested = toSuggestedEdges(drawnGraph, suggestedLines);
    return [...suggested.under, ...toFlowEdges(drawnGraph), ...suggested.over];
  }, [drawnGraph, suggestedLines]);

  // React Flow's own words for a box, which are English only.
  const ariaLabels = useMemo(
    () => ({
      // A box that is not draggable does not answer the arrow keys either.
      "node.a11yDescription.default": t(draggable ? "graph.arrange.boxHintMovable" : "graph.arrange.boxHint"),
      "node.a11yDescription.ariaLiveMessage": ({ direction, x, y }: { direction: string; x: number; y: number }) =>
        t(MOVED[direction as Direction], { x, y }),
    }),
    [t, draggable],
  );

  // A fresh picture: look at all of it again. Not `fitView`, which would leave the frames out. A drop asks for nothing.
  useEffect(() => {
    if (bounds) void flow?.fitBounds(bounds, { padding: "24px" });
  }, [flow, bounds]);

  if (gate?.kind === "large") {
    return (
      <GraphLayoutGate
        {...gate}
        nodes={graph.nodes.length}
        edges={graph.edges.length}
        canShowTopLevel={canShowTopLevel}
        onShowTopLevel={onShowTopLevel}
      />
    );
  }
  if (gate?.kind === "tooLarge") return <GraphLayoutGate kind="tooLarge" onShowTopLevel={onShowTopLevel} />;
  if (gate) return <GraphLayoutGate {...gate} />;
  const selected = drawnGraph?.nodes.find((node) => node.id === selectedId) ?? null;
  const move = (id: number, dx: number, dy: number) => {
    const to = canvas.moveBy(id, dx, dy);
    if (to) setAnnouncement(t(MOVED[directionOf(dx, dy)], { x: Math.trunc(to.x), y: Math.trunc(to.y) }));
  };
  return (
    <Paper
      withBorder
      radius="md"
      style={{ position: "relative", height: "max(420px, 65vh)", opacity: awaiting ? 0.5 : undefined }}
      aria-busy={awaiting || undefined}
      onPointerDownCapture={(event) => {
        if (event.isPrimary) canvas.interrupt();
        pressed.current = { x: event.clientX, y: event.clientY };
      }}
      onKeyDownCapture={(event) => {
        if (!MODIFIER_KEYS.has(event.key)) canvas.interrupt();
        // React Flow takes Escape for a selection key: it would select a box that is not selected, and take the focus off one
        // that is. Here Escape closes the panel and does nothing else.
        if (event.key === "Escape" && (event.target as Element).closest(".react-flow__node")) {
          event.stopPropagation();
          onSelect(null);
        }
      }}
    >
      <ReactFlow
        nodes={nodes}
        edges={edges}
        nodeTypes={NODE_TYPES}
        edgeTypes={EDGE_TYPES}
        onInit={setFlow}
        onNodesChange={onNodesChange}
        onNodeDragStart={canvas.hold}
        onNodeDragStop={(event) => {
          const { clientX, clientY } = "changedTouches" in event ? event.changedTouches[0] : event;
          canvas.release(Math.hypot(clientX - pressed.current.x, clientY - pressed.current.y) <= DRAG_THRESHOLD);
        }}
        onNodeClick={(_event, node) => canvas.select(Number(node.id))}
        onPaneClick={() => onSelect(null)}
        onEdgeClick={(_event, edge) => {
          const line = (edge.data as SuggestedEdgeData | undefined)?.line;
          if (line) onOpenSuggested?.(line);
        }}
        forceColorMode={colorScheme}
        onlyRenderVisibleElements={isVirtualized(nodes.length)}
        // React Flow forwards unknown props to its wrapper; tests read the drawn count here because a
        // virtualized canvas mounts only what is in view.
        data-drawn-nodes={nodes.length}
        minZoom={GRAPH_MIN_ZOOM}
        nodesDraggable={draggable}
        nodeDragThreshold={DRAG_THRESHOLD}
        selectNodesOnDrag={false}
        nodesConnectable={false}
        edgesFocusable={false}
        // One box is selected, the page's; none is ever removed.
        selectionKeyCode={null}
        multiSelectionKeyCode={null}
        deleteKeyCode={null}
        ariaLabelConfig={ariaLabels}
      >
        <GraphFrames frames={frames} />
        <Background />
        <Controls showInteractive={false} />
      </ReactFlow>
      {/* One row that wraps: where there is no room beside the panel, as on a phone, the panel goes under the note. */}
      <Box
        pos="absolute"
        top={8}
        left={8}
        right={12}
        style={{ display: "flex", flexWrap: "wrap", alignItems: "flex-start", gap: 8, zIndex: 5, pointerEvents: "none" }}
      >
        {arrangeable && (
          <GraphArrangementNote
            loadFailed={arrangement.phase === "loadError"}
            saveError={arrangement.saveError}
            onRetryLoad={arrangement.retryLoad}
            onRetrySave={arrangement.retrySave}
          />
        )}
        {selected && (
          <GraphNodePanel
            node={selected}
            isFocus={selected.id === focusId}
            onFocus={() => onFocus(selected)}
            onClose={() => onSelect(null)}
            onMove={movable ? (dx, dy) => move(selected.id, dx, dy) : undefined}
          />
        )}
      </Box>
      <VisuallyHidden aria-live="assertive" aria-atomic="true">
        {announcement}
      </VisuallyHidden>
    </Paper>
  );
}
