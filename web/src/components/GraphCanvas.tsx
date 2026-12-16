import { useEffect, useMemo, useState } from "react";
import { Paper, useComputedColorScheme } from "@mantine/core";
import { Background, Controls, ReactFlow, type ReactFlowInstance } from "@xyflow/react";
import "@xyflow/react/dist/style.css";
import type { Graph, GraphNode } from "../api/graph";
import { useGraphLayoutWorker } from "../hooks/useGraphLayoutWorker";
import {
  boundaryFrames,
  pictureBounds,
  toFlowEdges,
  toFlowNodes,
  toLayoutRequest,
  type AssetFlowNode,
} from "../utils/catalogGraph";
import { GRAPH_MIN_ZOOM, isVirtualized, LARGE_GRAPH_NODES } from "../utils/graphLayout";
import CatalogGraphNode from "./CatalogGraphNode";
import GraphFrames from "./GraphFrames";
import GraphLayoutGate from "./GraphLayoutGate";
import GraphLinkEdge from "./GraphLinkEdge";
import GraphNodePanel from "./GraphNodePanel";

const NODE_TYPES = { asset: CatalogGraphNode };
const EDGE_TYPES = { link: GraphLinkEdge };

/**
 * Lays a graph out off the main thread and draws it: the large-graph gate, the computing and failed states, then
 * the canvas with its boundary frames and the panel of the selected node. A graph is never empty here (the page
 * answers that itself).
 */
export default function GraphCanvas({
  graph,
  focusId,
  selectedId,
  onSelect,
  onFocus,
  canShowTopLevel,
  onShowTopLevel,
}: {
  graph: Graph;
  focusId: number | undefined;
  selectedId: number | null;
  onSelect: (id: number | null) => void;
  onFocus: (node: GraphNode) => void;
  /** Whether a coarser level exists to fall back to; the gates offer it when there is one. */
  canShowTopLevel: boolean;
  onShowTopLevel: () => void;
}) {
  const colorScheme = useComputedColorScheme("light");
  // "Show everything" is an answer about THIS graph; a different one asks again.
  const [shownAllFor, setShownAllFor] = useState<Graph | null>(null);
  const showAll = shownAllFor === graph;
  const tooLargeToAsk = graph.nodes.length > LARGE_GRAPH_NODES;
  const gated = tooLargeToAsk && !showAll;
  const job = useMemo(
    () => (gated ? null : { request: toLayoutRequest(graph, showAll), graph }),
    [graph, gated, showAll],
  );
  const layout = useGraphLayoutWorker(job);
  const [flow, setFlow] = useState<ReactFlowInstance<AssetFlowNode> | null>(null);

  const drawn = layout.result;
  const nodes = useMemo(
    () => (drawn ? toFlowNodes(drawn.source.graph, drawn.positions, selectedId, focusId) : []),
    [drawn, selectedId, focusId],
  );
  const edges = useMemo(() => (drawn ? toFlowEdges(drawn.source.graph) : []), [drawn]);
  const frames = useMemo(() => (drawn ? boundaryFrames(drawn.source.graph, drawn.positions) : []), [drawn]);

  // A fresh layout is a different picture: look at all of it again. Not `fitView`, which would leave the frames out.
  useEffect(() => {
    if (frames.length > 0) void flow?.fitBounds(pictureBounds(frames), { padding: "24px" });
  }, [flow, frames]);

  if (gated) {
    return (
      <GraphLayoutGate
        kind="large"
        nodes={graph.nodes.length}
        edges={graph.edges.length}
        canShowTopLevel={canShowTopLevel}
        onShowTopLevel={onShowTopLevel}
        onShowAll={() => setShownAllFor(graph)}
      />
    );
  }
  if (layout.status === "timeout" || layout.status === "error") {
    return showAll && tooLargeToAsk ? (
      <GraphLayoutGate kind="tooLarge" onShowTopLevel={onShowTopLevel} />
    ) : (
      <GraphLayoutGate kind="failed" timedOut={layout.status === "timeout"} onRetry={layout.retry} />
    );
  }
  if (!drawn) return <GraphLayoutGate kind="computing" />;

  const selected = drawn.source.graph.nodes.find((node) => node.id === selectedId) ?? null;
  return (
    <Paper withBorder radius="md" style={{ position: "relative", height: "max(420px, 65vh)" }}>
      <ReactFlow
        nodes={nodes}
        edges={edges}
        nodeTypes={NODE_TYPES}
        edgeTypes={EDGE_TYPES}
        onInit={setFlow}
        onNodeClick={(_event, node) => onSelect(Number(node.id))}
        onPaneClick={() => onSelect(null)}
        forceColorMode={colorScheme}
        onlyRenderVisibleElements={isVirtualized(nodes.length)}
        // React Flow forwards unknown props to its wrapper; tests read the drawn count here because a
        // virtualized canvas mounts only what is in view.
        data-drawn-nodes={nodes.length}
        minZoom={GRAPH_MIN_ZOOM}
        nodesDraggable={false}
        nodesConnectable={false}
        edgesFocusable={false}
      >
        <GraphFrames frames={frames} />
        <Background />
        <Controls showInteractive={false} />
      </ReactFlow>
      {selected && (
        <GraphNodePanel
          node={selected}
          isFocus={selected.id === focusId}
          onFocus={() => onFocus(selected)}
          onClose={() => onSelect(null)}
        />
      )}
    </Paper>
  );
}
