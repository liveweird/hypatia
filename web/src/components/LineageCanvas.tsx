import { useEffect, useLayoutEffect, useMemo, useRef, useState, type ReactNode } from "react";
import { Box, Paper, useComputedColorScheme } from "@mantine/core";
import { Background, Controls, ReactFlow, type Edge, type ReactFlowInstance } from "@xyflow/react";
import "@xyflow/react/dist/style.css";
import { useTranslation } from "react-i18next";
import { useGraphLayoutWorker } from "../hooks/useGraphLayoutWorker";
import { pictureBounds } from "../utils/catalogGraph";
import { GRAPH_MIN_ZOOM, isVirtualized, LARGE_GRAPH_NODES } from "../utils/graphLayout";
import { LineageActionsContext, type LineageActions } from "../utils/lineageActions";
import { colouringOf, MARK_VARIABLE, markStroke } from "../utils/lineageColours";
import {
  lineageFrames,
  toLineageEdges,
  toLineageLayoutRequest,
  toLineageNodes,
  type LineageEdgeData,
  type LineageFlowNode,
  type LineageModel,
  type LineageSelection,
  type LineageView,
} from "../utils/lineageGraph";
import GraphFrames from "./GraphFrames";
import GraphLayoutGate from "./GraphLayoutGate";
import GraphLinkEdge from "./GraphLinkEdge";
import LineageTableNode from "./LineageTableNode";

/** The page's actions, as one object for as long as the canvas lives: a new one at every render would redraw every node. */
function useStableActions(actions: LineageActions): LineageActions {
  const latest = useRef(actions);
  useLayoutEffect(() => {
    latest.current = actions;
  });
  const [stable] = useState<LineageActions>(() => ({
    onSelectTable: (tableId) => latest.current.onSelectTable(tableId),
    onPickColumn: (columnId) => latest.current.onPickColumn(columnId),
    onToggleRows: (tableId) => latest.current.onToggleRows(tableId),
  }));
  return stable;
}

const NODE_TYPES = { table: LineageTableNode };
const EDGE_TYPES = { link: GraphLinkEdge };

/**
 * Lays the lineage out off the main thread and draws it: the large-graph gate, the computing and failed states, then the canvas with
 * its database frames. The gate is `GraphCanvas`'s, without a coarser level to offer. The panel of what is selected floats over the
 * canvas, or stands under the gate where there is no canvas to float over.
 */
export default function LineageCanvas({
  model,
  view,
  onSelect,
  actions,
  panel,
}: {
  model: LineageModel;
  view: LineageView;
  onSelect: (selection: LineageSelection | null) => void;
  actions: LineageActions;
  panel: (floating: boolean) => ReactNode;
}) {
  const { t } = useTranslation();
  const colorScheme = useComputedColorScheme("light");
  const { expanded, path, selection } = view;
  const stableActions = useStableActions(actions);
  // "Show everything" is an answer about THIS answer; a different one asks again.
  const [shownAllFor, setShownAllFor] = useState<LineageModel["lineage"] | null>(null);
  const showAll = shownAllFor === model.lineage;
  const tooLargeToAsk = model.tables.size > LARGE_GRAPH_NODES;
  const gated = tooLargeToAsk && !showAll;
  const job = useMemo(
    () => (gated ? null : { request: toLineageLayoutRequest(model, expanded, showAll), model, expanded }),
    [model, expanded, gated, showAll],
  );
  const layout = useGraphLayoutWorker(job);
  const [flow, setFlow] = useState<ReactFlowInstance<LineageFlowNode> | null>(null);

  const drawn = layout.result;
  // The colouring of the picture that is drawn, which for the time of a layout is that of the answer before.
  const { by, key } = view.colouring;
  const colouring = useMemo(() => colouringOf(drawn?.source.model ?? null, by, key), [drawn, by, key]);
  const marked = colouring.marks?.classification;
  // The sizes are those the positions were computed for; what is lit, chosen and coloured is what it is now.
  const nodes = useMemo(
    () => (drawn ? toLineageNodes(drawn.source.model, drawn.positions, { expanded: drawn.source.expanded, path, selection, colouring }) : []),
    [drawn, path, selection, colouring],
  );
  const edges = useMemo(
    () => (drawn ? toLineageEdges(drawn.source.model, drawn.positions, { expanded: drawn.source.expanded, path, selection, colouring }) : []),
    [drawn, path, selection, colouring],
  );
  const frames = useMemo(() => (drawn ? lineageFrames(drawn.source.model, drawn.positions, drawn.source.expanded) : []), [drawn]);

  // A new answer is a different picture: look at all of it. Showing more rows of a table is the same picture, and does not move it.
  const fitted = useRef<{ flow: unknown; model: LineageModel } | null>(null);
  useEffect(() => {
    if (!flow || !drawn || frames.length === 0) return;
    if (fitted.current?.flow === flow && fitted.current.model === drawn.source.model) return;
    fitted.current = { flow, model: drawn.source.model };
    void flow.fitBounds(pictureBounds(frames), { padding: "24px" });
  }, [flow, drawn, frames]);

  const gate = (content: ReactNode) => (
    <Box>
      {content}
      {panel(false)}
    </Box>
  );
  if (gated) {
    return gate(
      <GraphLayoutGate
        kind="large"
        nodes={model.tables.size}
        edges={model.flows.size}
        canShowTopLevel={false}
        onShowTopLevel={() => {}}
        onShowAll={() => setShownAllFor(model.lineage)}
      />,
    );
  }
  if (layout.status === "timeout" || layout.status === "error") {
    return gate(
      showAll && tooLargeToAsk ? (
        <GraphLayoutGate kind="tooLarge" text={t(model.lineage.focusId === null ? "lineage.tooLarge" : "lineage.tooLargeFocus")} />
      ) : (
        <GraphLayoutGate kind="failed" timedOut={layout.status === "timeout"} onRetry={layout.retry} />
      ),
    );
  }
  if (!drawn) return gate(<GraphLayoutGate kind="computing" />);

  return (
    <Paper
      withBorder
      radius="md"
      // One classification is drawn at a time: its lines, arrows and icons all take this.
      style={{ position: "relative", height: "max(420px, 65vh)", ...(marked ? { [MARK_VARIABLE]: markStroke(marked.color) } : {}) }}
    >
      <LineageActionsContext.Provider value={stableActions}>
        <ReactFlow
          nodes={nodes}
          edges={edges}
          nodeTypes={NODE_TYPES}
          edgeTypes={EDGE_TYPES}
          onInit={setFlow}
          onPaneClick={() => onSelect(null)}
          onEdgeClick={(_event, edge: Edge) => {
            const line = (edge.data as LineageEdgeData | undefined)?.line;
            if (line) onSelect(line);
          }}
          forceColorMode={colorScheme}
          onlyRenderVisibleElements={isVirtualized(nodes.length)}
          // React Flow forwards unknown props to its wrapper; tests read the drawn count here.
          data-drawn-nodes={nodes.length}
          minZoom={GRAPH_MIN_ZOOM}
          nodesDraggable={false}
          nodesConnectable={false}
          nodesFocusable={false}
          edgesFocusable={false}
        >
          <GraphFrames frames={frames} />
          <Background />
          <Controls showInteractive={false} />
        </ReactFlow>
      </LineageActionsContext.Provider>
      {panel(true)}
    </Paper>
  );
}
